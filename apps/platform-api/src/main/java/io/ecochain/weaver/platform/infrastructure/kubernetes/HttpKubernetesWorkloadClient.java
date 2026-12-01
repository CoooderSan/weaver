package io.ecochain.weaver.platform.infrastructure.kubernetes;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.ecochain.weaver.platform.application.pool.KubernetesWorkloadClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Objects;

/**
 * 基于 in-cluster service account 的最小 K8s HTTP 客户端
 *
 * <p>只做 deployments/scale、HPA get/patch/delete、PDB get/delete/create；不引入完整 client-java 依赖。</p>
 */
public final class HttpKubernetesWorkloadClient implements KubernetesWorkloadClient {
    private static final Logger LOG = LoggerFactory.getLogger(HttpKubernetesWorkloadClient.class);

    private static final String FIELD_SPEC = "spec";
    private static final String FIELD_API_VERSION = "apiVersion";
    private static final String FIELD_MIN_REPLICAS = "minReplicas";
    private static final String FIELD_MAX_REPLICAS = "maxReplicas";
    private static final String FIELD_REPLICAS = "replicas";
    private static final String FIELD_MIN_AVAILABLE = "minAvailable";
    private static final String FIELD_SELECTOR = "selector";
    private static final String FIELD_MATCH_LABELS = "matchLabels";
    private static final String LABEL_APP = "app";

    private final HttpClient http;
    private final ObjectMapper json;
    private final String apiServer;
    private final String token;
    private final Duration requestTimeout;
    private final KubernetesApiPathTemplates paths;

    /**
     * 带可选集群 CA 的构造；路径模板由配置注入
     *
     * @param apiServer API Server 根 URL；不可空
     * @param token SA bearer；不可空
     * @param json JSON；不可空
     * @param connectTimeout 连接超时；不可空
     * @param requestTimeout 单次请求超时；不可空
     * @param sslContext 信任集群 CA；可空则用 JVM 默认
     * @param paths API 路径模板；不可空
     */
    public HttpKubernetesWorkloadClient(String apiServer,
                                        String token,
                                        ObjectMapper json,
                                        Duration connectTimeout,
                                        Duration requestTimeout,
                                        SSLContext sslContext,
                                        KubernetesApiPathTemplates paths) {
        this(apiServer, token, json, requestTimeout,
                HttpClient.newBuilder()
                        .connectTimeout(Objects.requireNonNull(connectTimeout, "connectTimeout"))
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .sslContext(sslContext == null ? defaultSsl() : sslContext)
                        .build(),
                paths);
    }

    /**
     * 可注入 HttpClient 与路径模板（单测 mock）
     *
     * @param apiServer API Server 根 URL；不可空
     * @param token SA bearer；不可空
     * @param json JSON；不可空
     * @param requestTimeout 单次请求超时；不可空
     * @param http 已装配的 HTTP 客户端；不可空
     * @param paths API 路径模板；不可空
     */
    public HttpKubernetesWorkloadClient(String apiServer,
                                        String token,
                                        ObjectMapper json,
                                        Duration requestTimeout,
                                        HttpClient http,
                                        KubernetesApiPathTemplates paths) {
        this.apiServer = Objects.requireNonNull(apiServer, "apiServer").replaceAll("/$", "");
        this.token = Objects.requireNonNull(token, "token");
        this.json = Objects.requireNonNull(json, "json");
        this.requestTimeout = Objects.requireNonNull(requestTimeout, "requestTimeout");
        this.http = Objects.requireNonNull(http, "http");
        this.paths = Objects.requireNonNull(paths, "paths");
    }

    /**
     * 从标准 in-cluster 环境装配客户端
     *
     * <p>生产路径读取 {@code KUBERNETES_SERVICE_HOST/PORT}；缺失时立即 fail-fast。
     * CI（如 Argo）Pod 常自带这两项 env，单测应走包内重载并注入
     * {@link KubernetesInClusterEndpoint#missingServiceEnv()}，避免误依赖宿主机集群环境。</p>
     *
     * @param json JSON；不可空
     * @param connectTimeout 连接超时；不可空
     * @param requestTimeout 请求超时；不可空
     * @param paths API 路径模板；不可空
     * @return 客户端
     */
    public static HttpKubernetesWorkloadClient inCluster(ObjectMapper json,
                                                         Duration connectTimeout,
                                                         Duration requestTimeout,
                                                         KubernetesApiPathTemplates paths) {
        return inCluster(json, connectTimeout, requestTimeout, paths,
                KubernetesInClusterEndpoint.fromProcessEnv());
    }

    /**
     * 可注入 in-cluster 端点的装配（包内单测隔离环境用）
     *
     * @param json JSON；不可空
     * @param connectTimeout 连接超时；不可空
     * @param requestTimeout 请求超时；不可空
     * @param paths API 路径模板；不可空
     * @param endpoint 服务发现与 SA 路径；不可空，host/port 空则 fail-fast
     * @return 客户端
     */
    static HttpKubernetesWorkloadClient inCluster(ObjectMapper json,
                                                  Duration connectTimeout,
                                                  Duration requestTimeout,
                                                  KubernetesApiPathTemplates paths,
                                                  KubernetesInClusterEndpoint endpoint) {
        Objects.requireNonNull(endpoint, "endpoint");
        String serviceHost = endpoint.serviceHost();
        String servicePort = endpoint.servicePort();
        // 与生产一致：缺 host/port 必须立刻失败，不得静默落到 noop
        if (serviceHost == null || serviceHost.isBlank()
                || servicePort == null || servicePort.isBlank()) {
            throw new IllegalStateException("in-cluster Kubernetes service env is missing");
        }
        String token;
        SSLContext ssl;
        try {
            token = Files.readString(endpoint.tokenPath()).trim();
            ssl = trustClusterCa(endpoint.caPath());
        } catch (IOException | GeneralSecurityException failure) {
            throw new IllegalStateException("service account credentials are unreadable", failure);
        }
        return new HttpKubernetesWorkloadClient("https://" + serviceHost + ":" + servicePort, token, json,
                connectTimeout, requestTimeout, ssl, paths);
    }

    private static SSLContext defaultSsl() {
        try {
            return SSLContext.getDefault();
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("default SSLContext unavailable", failure);
        }
    }

    /**
     * 信任 in-cluster CA
     *
     * @param caPath ca.crt 路径；不可空
     * @return SSLContext
     * @throws IOException 证书文件不可读
     * @throws GeneralSecurityException 证书或 KeyStore/SSL 初始化失败
     */
    static SSLContext trustClusterCa(Path caPath) throws IOException, GeneralSecurityException {
        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        X509Certificate ca = (X509Certificate) factory.generateCertificate(
                new ByteArrayInputStream(Files.readAllBytes(caPath)));
        KeyStore keyStore = KeyStore.getInstance(KeyStore.getDefaultType());
        keyStore.load(null, null);
        keyStore.setCertificateEntry("kubernetes-ca", ca);
        TrustManagerFactory trustManagers = TrustManagerFactory.getInstance(
                TrustManagerFactory.getDefaultAlgorithm());
        trustManagers.init(keyStore);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, trustManagers.getTrustManagers(), null);
        return context;
    }

    @Override
    public int readDesiredReplicas(String namespace, String deploymentName) {
        JsonNode scale = getJson(paths.scalePathTemplate().formatted(namespace, deploymentName));
        return scale.path(FIELD_SPEC).path(FIELD_REPLICAS).asInt(0);
    }

    @Override
    public void scaleDeployment(String namespace, String deploymentName, int replicas) {
        if (replicas < 0) {
            throw new IllegalArgumentException("replicas must not be negative");
        }
        JsonNode current = getJson(paths.scalePathTemplate().formatted(namespace, deploymentName));
        ObjectNode body = asObject(current).deepCopy();
        ensureObject(body, FIELD_SPEC).put(FIELD_REPLICAS, replicas);
        putJson(paths.scalePathTemplate().formatted(namespace, deploymentName), body);
        LOG.info("scaled deployment ns={} name={} replicas={}", namespace, deploymentName, replicas);
    }

    @Override
    public HpaDrainResult drainHpa(String namespace, String hpaName, int minReplicas) {
        if (hpaName == null || hpaName.isBlank()) {
            return HpaDrainResult.SKIPPED;
        }
        if (minReplicas < 0) {
            throw new IllegalArgumentException("minReplicas must not be negative");
        }
        try {
            JsonNode hpa = getJson(paths.hpaPathTemplate().formatted(namespace, hpaName));
            ObjectNode body = asObject(hpa).deepCopy();
            ensureObject(body, FIELD_SPEC).put(FIELD_MIN_REPLICAS, minReplicas);
            putJson(paths.hpaPathTemplate().formatted(namespace, hpaName), body);
            return HpaDrainResult.PATCHED;
        } catch (KubernetesApiException failure) {
            // 部分集群策略拒 min=0：改为删除 HPA，再由 scale 收光（G-B 备用）
            if (minReplicas == 0 && (failure.status() == 422 || failure.status() == 400)) {
                LOG.warn("HPA rejected minReplicas=0; deleting hpa ns={} name={}", namespace, hpaName);
                delete(paths.hpaPathTemplate().formatted(namespace, hpaName));
                return HpaDrainResult.DELETED;
            }
            throw failure;
        }
    }

    @Override
    public void resumeHpa(String namespace, String hpaName, String deploymentName, int minReplicas, int maxReplicas) {
        if (hpaName == null || hpaName.isBlank()) {
            return;
        }
        if (minReplicas < 1 || maxReplicas < minReplicas) {
            throw new IllegalArgumentException("invalid HPA replica bounds");
        }
        try {
            JsonNode hpa = getJson(paths.hpaPathTemplate().formatted(namespace, hpaName));
            ObjectNode body = asObject(hpa).deepCopy();
            ObjectNode spec = ensureObject(body, FIELD_SPEC);
            spec.put(FIELD_MIN_REPLICAS, minReplicas);
            spec.put(FIELD_MAX_REPLICAS, maxReplicas);
            putJson(paths.hpaPathTemplate().formatted(namespace, hpaName), body);
        } catch (KubernetesApiException missing) {
            if (missing.status() != 404) {
                throw missing;
            }
            // drain 时删过 HPA：按最小模板重建，保留 scaleTargetRef 指向同 Deployment
            ObjectNode created = json.createObjectNode();
            created.put(FIELD_API_VERSION, "autoscaling/v2");
            created.put("kind", "HorizontalPodAutoscaler");
            created.putObject("metadata").put("name", hpaName).put("namespace", namespace);
            ObjectNode spec = created.putObject(FIELD_SPEC);
            spec.putObject("scaleTargetRef")
                    .put(FIELD_API_VERSION, "apps/v1")
                    .put("kind", "Deployment")
                    .put("name", deploymentName);
            spec.put(FIELD_MIN_REPLICAS, minReplicas);
            spec.put(FIELD_MAX_REPLICAS, maxReplicas);
            spec.putArray("metrics").addObject()
                    .put("type", "Resource")
                    .putObject("resource")
                    .put("name", "cpu")
                    .putObject("target")
                    .put("type", "Utilization")
                    .put("averageUtilization", 70);
            postJson(paths.hpaCollectionPathTemplate().formatted(namespace), created);
        }
    }

    @Override
    public PdbDrainResult drainPdb(String namespace, String pdbName) {
        if (pdbName == null || pdbName.isBlank()) {
            return PdbDrainResult.SKIPPED;
        }
        try {
            // 先 GET 确认存在，再 DELETE；404 视为已放行（MISSING）
            getJson(paths.pdbPathTemplate().formatted(namespace, pdbName));
            delete(paths.pdbPathTemplate().formatted(namespace, pdbName));
            LOG.info("deleted pdb ns={} name={} for pool drain", namespace, pdbName);
            return PdbDrainResult.DELETED;
        } catch (KubernetesApiException missing) {
            if (missing.status() == 404) {
                return PdbDrainResult.MISSING;
            }
            throw missing;
        }
    }

    @Override
    public void resumePdb(String namespace, String pdbName, String deploymentName, int minAvailable) {
        if (pdbName == null || pdbName.isBlank()) {
            return;
        }
        Objects.requireNonNull(deploymentName, "deploymentName");
        if (minAvailable < 1) {
            throw new IllegalArgumentException("minAvailable must be >= 1");
        }
        try {
            JsonNode pdb = getJson(paths.pdbPathTemplate().formatted(namespace, pdbName));
            ObjectNode body = asObject(pdb).deepCopy();
            ensureObject(body, FIELD_SPEC).put(FIELD_MIN_AVAILABLE, minAvailable);
            putJson(paths.pdbPathTemplate().formatted(namespace, pdbName), body);
        } catch (KubernetesApiException missing) {
            if (missing.status() != 404) {
                throw missing;
            }
            // drain 时删过 PDB：按 tip pdb.yaml 最小合同重建（minAvailable + app selector）
            ObjectNode created = json.createObjectNode();
            created.put(FIELD_API_VERSION, "policy/v1");
            created.put("kind", "PodDisruptionBudget");
            created.putObject("metadata").put("name", pdbName).put("namespace", namespace);
            ObjectNode spec = created.putObject(FIELD_SPEC);
            spec.put(FIELD_MIN_AVAILABLE, minAvailable);
            spec.putObject(FIELD_SELECTOR)
                    .putObject(FIELD_MATCH_LABELS)
                    .put(LABEL_APP, deploymentName);
            postJson(paths.pdbCollectionPathTemplate().formatted(namespace), created);
            LOG.info("recreated pdb ns={} name={} minAvailable={}", namespace, pdbName, minAvailable);
        }
    }

    @Override
    public boolean waitReady(String namespace, String deploymentName, int desiredReplicas, long timeoutMs) {
        long deadline = System.currentTimeMillis() + Math.max(1L, timeoutMs);
        while (System.currentTimeMillis() < deadline) {
            JsonNode deploy = getJson(paths.deployPathTemplate().formatted(namespace, deploymentName));
            int ready = deploy.path("status").path("readyReplicas").asInt(0);
            int updated = deploy.path("status").path("updatedReplicas").asInt(0);
            if (desiredReplicas == 0 && ready == 0) {
                return true;
            }
            if (ready >= desiredReplicas && updated >= desiredReplicas) {
                return true;
            }
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                break;
            }
            // 轮询间隔不超过剩余预算，短 timeout 单测不必空等满 1s
            try {
                Thread.sleep(Math.min(1_000L, remaining));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    /**
     * 将 JsonNode 收窄为 ObjectNode；非对象时抛错，避免 ObjectNode.with 弃用 API
     *
     * @param node API 响应；不可空
     * @return ObjectNode
     */
    private static ObjectNode asObject(JsonNode node) {
        if (node instanceof ObjectNode objectNode) {
            return objectNode;
        }
        throw new IllegalStateException("expected kubernetes object response");
    }

    /**
     * 确保 parent 下存在可写对象字段（替代 deprecated JsonNode.with）
     *
     * @param parent 父节点；不可空
     * @param field 字段名；不可空
     * @return 既有或新建的 ObjectNode
     */
    private static ObjectNode ensureObject(ObjectNode parent, String field) {
        JsonNode existing = parent.get(field);
        if (existing instanceof ObjectNode objectNode) {
            return objectNode;
        }
        return parent.putObject(field);
    }

    private JsonNode getJson(String path) {
        return exchange("GET", path, null);
    }

    private void putJson(String path, JsonNode body) {
        exchange("PUT", path, body);
    }

    private void postJson(String path, JsonNode body) {
        exchange("POST", path, body);
    }

    private void delete(String path) {
        exchange("DELETE", path, null);
    }

    private JsonNode exchange(String method, String path, JsonNode body) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(apiServer + path))
                    .timeout(requestTimeout)
                    .header("Authorization", "Bearer " + token)
                    .header("Accept", "application/json");
            if (body == null) {
                builder.method(method, HttpRequest.BodyPublishers.noBody());
            } else {
                builder.header("Content-Type", "application/json");
                builder.method(method, HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
            }
            HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 300) {
                throw new KubernetesApiException(response.statusCode(), response.body());
            }
            if (response.body() == null || response.body().isBlank()) {
                return json.createObjectNode();
            }
            return json.readTree(response.body());
        } catch (KubernetesApiException failure) {
            throw failure;
        } catch (IOException failure) {
            throw new IllegalStateException("kubernetes api failed: " + method + " " + path, failure);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("kubernetes api interrupted: " + method + " " + path);
        }
    }

    /** K8s API 非 2xx */
    public static final class KubernetesApiException extends RuntimeException {
        private final int status;

        /**
         * @param status HTTP 状态
         * @param body 响应体；可空
         */
        public KubernetesApiException(int status, String body) {
            super("kubernetes api status=" + status + " body=" + summarize(body));
            this.status = status;
        }

        /**
         * @return HTTP 状态码
         */
        public int status() {
            return status;
        }

        private static String summarize(String body) {
            if (body == null) {
                return "";
            }
            return body.length() > 512 ? body.substring(0, 512) : body;
        }
    }
}
