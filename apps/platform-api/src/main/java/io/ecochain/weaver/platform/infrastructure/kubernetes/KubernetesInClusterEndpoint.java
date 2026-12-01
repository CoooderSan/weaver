package io.ecochain.weaver.platform.infrastructure.kubernetes;

import java.nio.file.Path;
import java.util.Objects;

/**
 * in-cluster 服务发现与 SA 凭据路径
 *
 * <p>生产从进程 env 读取；单测可显式构造缺失 host/port，避免 Argo Pod 自带
 * {@code KUBERNETES_SERVICE_*} 导致 fail-fast 断言假绿。</p>
 *
 * @param serviceHost {@code KUBERNETES_SERVICE_HOST}；空或空白时装配 fail-fast
 * @param servicePort {@code KUBERNETES_SERVICE_PORT}；空或空白时装配 fail-fast
 * @param tokenPath SA token 文件；不可空
 * @param caPath 集群 CA 文件；不可空
 */
public record KubernetesInClusterEndpoint(
        String serviceHost,
        String servicePort,
        Path tokenPath,
        Path caPath) {

    static final Path DEFAULT_SA_TOKEN =
            Path.of("/var/run/secrets/kubernetes.io/serviceaccount/token");
    static final Path DEFAULT_SA_CA =
            Path.of("/var/run/secrets/kubernetes.io/serviceaccount/ca.crt");

    /**
     * @param serviceHost 服务 host；可空（表示缺失）
     * @param servicePort 服务 port；可空（表示缺失）
     * @param tokenPath SA token；不可空
     * @param caPath 集群 CA；不可空
     */
    public KubernetesInClusterEndpoint {
        Objects.requireNonNull(tokenPath, "tokenPath");
        Objects.requireNonNull(caPath, "caPath");
    }

    /**
     * 从当前进程标准 in-cluster env 与默认 SA 路径构造
     *
     * @return 端点描述；host/port 可能为空，由调用方 fail-fast
     */
    public static KubernetesInClusterEndpoint fromProcessEnv() {
        return new KubernetesInClusterEndpoint(
                System.getenv("KUBERNETES_SERVICE_HOST"),
                System.getenv("KUBERNETES_SERVICE_PORT"),
                DEFAULT_SA_TOKEN,
                DEFAULT_SA_CA);
    }

    /**
     * 缺 service env 的夹具（单测断言 fail-fast）
     *
     * @return host/port 均为 null 的端点
     */
    static KubernetesInClusterEndpoint missingServiceEnv() {
        return new KubernetesInClusterEndpoint(null, null, DEFAULT_SA_TOKEN, DEFAULT_SA_CA);
    }
}
