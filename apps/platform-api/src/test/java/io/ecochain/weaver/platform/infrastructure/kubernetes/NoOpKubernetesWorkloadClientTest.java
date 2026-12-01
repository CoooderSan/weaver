package io.ecochain.weaver.platform.infrastructure.kubernetes;

import io.ecochain.weaver.platform.application.pool.KubernetesWorkloadClient;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * NoOp 客户端全路径：本地未配 SA 时安全返回
 */
class NoOpKubernetesWorkloadClientTest {
    private final NoOpKubernetesWorkloadClient client = new NoOpKubernetesWorkloadClient();

    @Test
    void allOperationsAreSafeNoops() {
        assertThat(client.readDesiredReplicas("ns", "dep")).isZero();
        client.scaleDeployment("ns", "dep", 2);
        assertThat(client.drainHpa("ns", null, 0)).isEqualTo(KubernetesWorkloadClient.HpaDrainResult.SKIPPED);
        assertThat(client.drainHpa("ns", "hpa", 0)).isEqualTo(KubernetesWorkloadClient.HpaDrainResult.PATCHED);
        client.resumeHpa("ns", "hpa", "dep", 1, 4);
        assertThat(client.drainPdb("ns", null)).isEqualTo(KubernetesWorkloadClient.PdbDrainResult.SKIPPED);
        assertThat(client.drainPdb("ns", "pdb")).isEqualTo(KubernetesWorkloadClient.PdbDrainResult.DELETED);
        client.resumePdb("ns", "pdb", "dep", 1);
        assertThat(client.waitReady("ns", "dep", 2, 10)).isTrue();
    }
}
