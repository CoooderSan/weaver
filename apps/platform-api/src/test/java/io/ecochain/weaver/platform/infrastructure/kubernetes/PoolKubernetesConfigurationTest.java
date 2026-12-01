package io.ecochain.weaver.platform.infrastructure.kubernetes;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.application.pool.KubernetesWorkloadClient;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 池 K8s 装配：默认 noop，启用时要求 in-cluster env；路径来自配置参数
 */
class PoolKubernetesConfigurationTest {
    private static final KubernetesApiPathTemplates PATHS = new KubernetesApiPathTemplates(
            "/apis/apps/v1/namespaces/%s/deployments/%s/scale",
            "/apis/apps/v1/namespaces/%s/deployments/%s",
            "/apis/autoscaling/v2/namespaces/%s/horizontalpodautoscalers/%s",
            "/apis/autoscaling/v2/namespaces/%s/horizontalpodautoscalers",
            "/apis/policy/v1/namespaces/%s/poddisruptionbudgets/%s",
            "/apis/policy/v1/namespaces/%s/poddisruptionbudgets");

    private final PoolKubernetesConfiguration configuration = new PoolKubernetesConfiguration();

    @Test
    void disabledReturnsNoOpClient() {
        // 显式传入缺失端点，避免 Argo Pod 自带 KUBERNETES_SERVICE_* 干扰 noop 路径断言
        KubernetesWorkloadClient client = configuration.kubernetesWorkloadClient(
                false,
                new ObjectMapper(),
                Duration.ofSeconds(1),
                Duration.ofSeconds(1),
                PATHS,
                KubernetesInClusterEndpoint.missingServiceEnv());
        assertThat(client).isInstanceOf(NoOpKubernetesWorkloadClient.class);
        assertThat(client.waitReady("ns", "dep", 1, 10)).isTrue();
    }

    @Test
    void enabledWithoutClusterEnvFailsFast() {
        ObjectMapper json = new ObjectMapper();
        Duration connect = Duration.ofSeconds(1);
        Duration request = Duration.ofSeconds(1);
        KubernetesInClusterEndpoint missing = KubernetesInClusterEndpoint.missingServiceEnv();
        // 单次方法调用满足 S5778；不读 System.getenv，避免 Argo 门禁假绿
        assertThatThrownBy(() -> configuration.kubernetesWorkloadClient(
                true, json, connect, request, PATHS, missing))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("in-cluster");
    }
}
