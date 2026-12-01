package io.ecochain.weaver.platform.infrastructure.kubernetes;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.ecochain.weaver.platform.application.pool.KubernetesWorkloadClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 用本机 HttpServer 覆盖 K8s HTTP 客户端主路径（scale / HPA / waitReady / 错误码）
 */
class HttpKubernetesWorkloadClientTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    /** 单测注入的路径模板；生产路径只放 application.yaml，避免主源码 S1075 */
    private static final KubernetesApiPathTemplates PATHS = new KubernetesApiPathTemplates(
            "/apis/apps/v1/namespaces/%s/deployments/%s/scale",
            "/apis/apps/v1/namespaces/%s/deployments/%s",
            "/apis/autoscaling/v2/namespaces/%s/horizontalpodautoscalers/%s",
            "/apis/autoscaling/v2/namespaces/%s/horizontalpodautoscalers",
            "/apis/policy/v1/namespaces/%s/poddisruptionbudgets/%s",
            "/apis/policy/v1/namespaces/%s/poddisruptionbudgets");

    private HttpServer server;
    private String baseUrl;
    private final List<CapturedCall> captured = new ArrayList<>();

    @BeforeEach
    void startServer() throws IOException {
        captured.clear();
        server = HttpServer.create(new InetSocketAddress(0), 0);
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void sslConstructorCanReadDesiredReplicasAgainstHttpServer() {
        server.createContext("/apis/apps/v1/namespaces/ns/deployments/dep/scale", exchange ->
                respond(exchange, 200, scaleBody(5)));
        server.start();

        HttpKubernetesWorkloadClient underTest = new HttpKubernetesWorkloadClient(
                baseUrl, "token", JSON, Duration.ofSeconds(1), Duration.ofSeconds(1), null, PATHS);

        assertThat(underTest.readDesiredReplicas("ns", "dep")).isEqualTo(5);
    }

    @Test
    void readDesiredReplicasAndScaleDeployment() {
        AtomicInteger gets = new AtomicInteger();
        server.createContext("/apis/apps/v1/namespaces/ns/deployments/dep/scale", exchange -> {
            captured.add(capture(exchange));
            if ("GET".equals(exchange.getRequestMethod())) {
                // 第二次故意无 spec，覆盖 ensureObject#putObject
                respond(exchange, 200, gets.getAndIncrement() == 0 ? scaleBody(1) : "{\"kind\":\"Scale\"}");
            } else if ("PUT".equals(exchange.getRequestMethod())) {
                JsonNode body = JSON.readTree(exchange.getRequestBody());
                assertThat(body.path("spec").path("replicas").asInt()).isIn(3, 4);
                respond(exchange, 200, body.toString());
            } else {
                respond(exchange, 405, "");
            }
        });
        server.start();

        HttpKubernetesWorkloadClient underTest = client();
        assertThat(underTest.readDesiredReplicas("ns", "dep")).isEqualTo(1);
        underTest.scaleDeployment("ns", "dep", 3);
        underTest.scaleDeployment("ns", "dep", 4);
        assertThat(captured).extracting(CapturedCall::method).contains("GET", "PUT");
    }

    @Test
    void exchangeAcceptsBlankSuccessBody() {
        AtomicInteger puts = new AtomicInteger();
        server.createContext("/apis/apps/v1/namespaces/ns/deployments/dep/scale", exchange -> {
            captured.add(capture(exchange));
            if ("GET".equals(exchange.getRequestMethod())) {
                respond(exchange, 200, scaleBody(0));
            } else {
                puts.incrementAndGet();
                respond(exchange, 200, "");
            }
        });
        server.start();
        client().scaleDeployment("ns", "dep", 0);
        assertThat(puts.get()).isEqualTo(1);
        assertThat(captured).extracting(CapturedCall::method).contains("PUT");
    }

    @Test
    void scaleRejectsNegativeReplicas() {
        server.start();
        HttpKubernetesWorkloadClient underTest = client();
        assertThatThrownBy(() -> underTest.scaleDeployment("ns", "dep", -1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("negative");
    }

    @Test
    void drainHpaPatchesMinReplicasAndSkipsBlankName() {
        server.createContext("/apis/autoscaling/v2/namespaces/ns/horizontalpodautoscalers/hpa", exchange -> {
            captured.add(capture(exchange));
            if ("GET".equals(exchange.getRequestMethod())) {
                respond(exchange, 200, hpaBody(2, 6));
            } else {
                JsonNode body = JSON.readTree(exchange.getRequestBody());
                assertThat(body.path("spec").path("minReplicas").asInt()).isZero();
                respond(exchange, 200, body.toString());
            }
        });
        server.start();

        HttpKubernetesWorkloadClient underTest = client();
        assertThat(underTest.drainHpa("ns", " ", 0)).isEqualTo(KubernetesWorkloadClient.HpaDrainResult.SKIPPED);
        assertThat(underTest.drainHpa("ns", "hpa", 0)).isEqualTo(KubernetesWorkloadClient.HpaDrainResult.PATCHED);
    }

    @Test
    void drainHpaDeletesWhenMinZeroRejected() {
        AtomicInteger gets = new AtomicInteger();
        server.createContext("/apis/autoscaling/v2/namespaces/ns/horizontalpodautoscalers/hpa", exchange -> {
            captured.add(capture(exchange));
            if ("GET".equals(exchange.getRequestMethod())) {
                gets.incrementAndGet();
                respond(exchange, 200, hpaBody(1, 4));
            } else if ("PUT".equals(exchange.getRequestMethod())) {
                respond(exchange, 422, "{\"reason\":\"Invalid\"}");
            } else if ("DELETE".equals(exchange.getRequestMethod())) {
                respond(exchange, 200, "");
            } else {
                respond(exchange, 405, "");
            }
        });
        server.start();

        assertThat(client().drainHpa("ns", "hpa", 0))
                .isEqualTo(KubernetesWorkloadClient.HpaDrainResult.DELETED);
        assertThat(captured).extracting(CapturedCall::method).contains("DELETE");
        assertThat(gets.get()).isPositive();
    }

    @Test
    void drainHpaRethrowsNonPolicyErrors() {
        server.createContext("/apis/autoscaling/v2/namespaces/ns/horizontalpodautoscalers/hpa", exchange -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                respond(exchange, 200, hpaBody(1, 4));
            } else {
                respond(exchange, 500, "boom");
            }
        });
        server.start();

        HttpKubernetesWorkloadClient underTest = client();
        assertThatThrownBy(() -> underTest.drainHpa("ns", "hpa", 0))
                .isInstanceOf(HttpKubernetesWorkloadClient.KubernetesApiException.class)
                .extracting(ex -> ((HttpKubernetesWorkloadClient.KubernetesApiException) ex).status())
                .isEqualTo(500);
    }

    @Test
    void drainRejectsNegativeMinReplicas() {
        server.start();
        HttpKubernetesWorkloadClient underTest = client();
        assertThatThrownBy(() -> underTest.drainHpa("ns", "hpa", -1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void resumeHpaPatchesExistingAndRecreatesMissing() {
        AtomicInteger gets = new AtomicInteger();
        server.createContext("/apis/autoscaling/v2/namespaces/ns/horizontalpodautoscalers/hpa", exchange -> {
            captured.add(capture(exchange));
            if ("GET".equals(exchange.getRequestMethod())) {
                if (gets.getAndIncrement() == 0) {
                    respond(exchange, 200, hpaBody(1, 4));
                } else {
                    respond(exchange, 404, "missing");
                }
            } else if ("PUT".equals(exchange.getRequestMethod())) {
                JsonNode body = JSON.readTree(exchange.getRequestBody());
                assertThat(body.path("spec").path("minReplicas").asInt()).isEqualTo(2);
                assertThat(body.path("spec").path("maxReplicas").asInt()).isEqualTo(8);
                respond(exchange, 200, body.toString());
            } else {
                respond(exchange, 405, "");
            }
        });
        server.createContext("/apis/autoscaling/v2/namespaces/ns/horizontalpodautoscalers", exchange -> {
            captured.add(capture(exchange));
            assertThat(exchange.getRequestMethod()).isEqualTo("POST");
            JsonNode body = JSON.readTree(exchange.getRequestBody());
            assertThat(body.path("kind").asText()).isEqualTo("HorizontalPodAutoscaler");
            assertThat(body.path("spec").path("minReplicas").asInt()).isEqualTo(2);
            respond(exchange, 201, body.toString());
        });
        server.start();

        HttpKubernetesWorkloadClient underTest = client();
        underTest.resumeHpa("ns", "hpa", "dep", 2, 8);
        underTest.resumeHpa("ns", "hpa", "dep", 2, 8);
        underTest.resumeHpa("ns", " ", "dep", 2, 8);
        assertThat(captured).extracting(CapturedCall::method).contains("POST");
    }

    @Test
    void resumeHpaValidatesBoundsAndRethrowsNon404() {
        server.createContext("/apis/autoscaling/v2/namespaces/ns/horizontalpodautoscalers/hpa", exchange ->
                respond(exchange, 403, "denied"));
        server.start();

        HttpKubernetesWorkloadClient underTest = client();
        assertThatThrownBy(() -> underTest.resumeHpa("ns", "hpa", "dep", 0, 2))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> underTest.resumeHpa("ns", "hpa", "dep", 3, 2))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> underTest.resumeHpa("ns", "hpa", "dep", 2, 4))
                .isInstanceOf(HttpKubernetesWorkloadClient.KubernetesApiException.class)
                .extracting(ex -> ((HttpKubernetesWorkloadClient.KubernetesApiException) ex).status())
                .isEqualTo(403);
    }

    @Test
    void drainPdbDeletesExistingAndTreatsMissingAsMissing() {
        AtomicInteger gets = new AtomicInteger();
        server.createContext("/apis/policy/v1/namespaces/ns/poddisruptionbudgets/pdb", exchange -> {
            captured.add(capture(exchange));
            if ("GET".equals(exchange.getRequestMethod())) {
                if (gets.getAndIncrement() == 0) {
                    respond(exchange, 200, pdbBody(1));
                } else {
                    respond(exchange, 404, "gone");
                }
            } else if ("DELETE".equals(exchange.getRequestMethod())) {
                respond(exchange, 200, "");
            } else {
                respond(exchange, 405, "");
            }
        });
        server.start();

        HttpKubernetesWorkloadClient underTest = client();
        assertThat(underTest.drainPdb("ns", " ")).isEqualTo(KubernetesWorkloadClient.PdbDrainResult.SKIPPED);
        assertThat(underTest.drainPdb("ns", "pdb")).isEqualTo(KubernetesWorkloadClient.PdbDrainResult.DELETED);
        assertThat(underTest.drainPdb("ns", "pdb")).isEqualTo(KubernetesWorkloadClient.PdbDrainResult.MISSING);
        assertThat(captured).extracting(CapturedCall::method).contains("DELETE");
    }

    @Test
    void resumePdbPatchesExistingAndRecreatesMissing() {
        AtomicInteger gets = new AtomicInteger();
        server.createContext("/apis/policy/v1/namespaces/ns/poddisruptionbudgets/pdb", exchange -> {
            captured.add(capture(exchange));
            if ("GET".equals(exchange.getRequestMethod())) {
                if (gets.getAndIncrement() == 0) {
                    respond(exchange, 200, pdbBody(1));
                } else {
                    respond(exchange, 404, "missing");
                }
            } else if ("PUT".equals(exchange.getRequestMethod())) {
                JsonNode body = JSON.readTree(exchange.getRequestBody());
                assertThat(body.path("spec").path("minAvailable").asInt()).isEqualTo(1);
                respond(exchange, 200, body.toString());
            } else {
                respond(exchange, 405, "");
            }
        });
        server.createContext("/apis/policy/v1/namespaces/ns/poddisruptionbudgets", exchange -> {
            captured.add(capture(exchange));
            assertThat(exchange.getRequestMethod()).isEqualTo("POST");
            JsonNode body = JSON.readTree(exchange.getRequestBody());
            assertThat(body.path("kind").asText()).isEqualTo("PodDisruptionBudget");
            assertThat(body.path("spec").path("minAvailable").asInt()).isEqualTo(1);
            assertThat(body.path("spec").path("selector").path("matchLabels").path("app").asText())
                    .isEqualTo("dep");
            respond(exchange, 201, body.toString());
        });
        server.start();

        HttpKubernetesWorkloadClient underTest = client();
        underTest.resumePdb("ns", "pdb", "dep", 1);
        underTest.resumePdb("ns", "pdb", "dep", 1);
        underTest.resumePdb("ns", " ", "dep", 1);
        assertThat(captured).extracting(CapturedCall::method).contains("POST");
    }

    @Test
    void waitReadyReturnsTrueWhenReplicasMatchAndFalseOnTimeout() {
        AtomicInteger polls = new AtomicInteger();
        server.createContext("/apis/apps/v1/namespaces/ns/deployments/dep", exchange -> {
            int n = polls.getAndIncrement();
            ObjectNode body = JSON.createObjectNode();
            ObjectNode status = body.putObject("status");
            if (n == 0) {
                status.put("readyReplicas", 0);
                status.put("updatedReplicas", 0);
            } else {
                status.put("readyReplicas", 2);
                status.put("updatedReplicas", 2);
            }
            respond(exchange, 200, body.toString());
        });
        server.start();

        HttpKubernetesWorkloadClient underTest = client();
        assertThat(underTest.waitReady("ns", "dep", 0, 50)).isTrue();
        assertThat(underTest.waitReady("ns", "dep", 2, 2_000)).isTrue();
        assertThat(underTest.waitReady("ns", "dep", 9, 40)).isFalse();
    }

    @Test
    void kubernetesApiExceptionSummarizesLongBodies() {
        String body = "x".repeat(600);
        var ex = new HttpKubernetesWorkloadClient.KubernetesApiException(400, body);
        assertThat(ex.getMessage()).contains("status=400");
        assertThat(ex.getMessage().length()).isLessThan(body.length() + 64);
        assertThat(new HttpKubernetesWorkloadClient.KubernetesApiException(404, null).getMessage())
                .contains("status=404");
    }

    @Test
    void trustClusterCaLoadsPemFile() throws Exception {
        Path dir = Files.createTempDirectory("weaver-k8s-ca");
        Path key = dir.resolve("key.pem");
        Path cert = dir.resolve("ca.crt");
        Process process = new ProcessBuilder(
                "openssl", "req", "-x509", "-newkey", "rsa:2048",
                "-keyout", key.toString(),
                "-out", cert.toString(),
                "-days", "1", "-nodes", "-subj", "/CN=weaver-test-ca")
                .redirectErrorStream(true)
                .start();
        int code = process.waitFor();
        assertThat(code).as(new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8)).isZero();

        assertThat(HttpKubernetesWorkloadClient.trustClusterCa(cert)).isNotNull();
    }

    @Test
    void inClusterRequiresServiceEnv() {
        Duration connect = Duration.ofSeconds(1);
        Duration request = Duration.ofSeconds(1);
        // 端点在 lambda 外构造，满足 S5778；显式缺失 env，避免 Argo Pod 假绿
        KubernetesInClusterEndpoint missing = KubernetesInClusterEndpoint.missingServiceEnv();
        assertThatThrownBy(() -> HttpKubernetesWorkloadClient.inCluster(
                JSON, connect, request, PATHS, missing))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("in-cluster");
    }

    private HttpKubernetesWorkloadClient client() {
        return new HttpKubernetesWorkloadClient(
                baseUrl,
                "token",
                JSON,
                Duration.ofSeconds(2),
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build(),
                PATHS);
    }

    private static String scaleBody(int replicas) {
        try {
            ObjectNode body = JSON.createObjectNode();
            body.putObject("spec").put("replicas", replicas);
            return JSON.writeValueAsString(body);
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static String hpaBody(int min, int max) {
        try {
            ObjectNode body = JSON.createObjectNode();
            ObjectNode spec = body.putObject("spec");
            spec.put("minReplicas", min);
            spec.put("maxReplicas", max);
            return JSON.writeValueAsString(body);
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static String pdbBody(int minAvailable) {
        try {
            ObjectNode body = JSON.createObjectNode();
            body.putObject("spec").put("minAvailable", minAvailable);
            return JSON.writeValueAsString(body);
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static CapturedCall capture(HttpExchange exchange) {
        return new CapturedCall(exchange.getRequestMethod(), exchange.getRequestURI().getPath());
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        } else {
            exchange.close();
        }
    }

    private record CapturedCall(String method, String path) {}
}
