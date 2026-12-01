package io.ecochain.weaver.platform.infrastructure.kubernetes;

import io.ecochain.weaver.platform.application.pool.KubernetesWorkloadClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 默认关闭的 K8s 客户端：记录意图但不触达集群（本地 / 未配 SA 时安全）
 */
public final class NoOpKubernetesWorkloadClient implements KubernetesWorkloadClient {
    private static final Logger LOG = LoggerFactory.getLogger(NoOpKubernetesWorkloadClient.class);

    @Override
    public int readDesiredReplicas(String namespace, String deploymentName) {
        LOG.debug("noop k8s readDesiredReplicas ns={} deploy={}", namespace, deploymentName);
        return 0;
    }

    @Override
    public void scaleDeployment(String namespace, String deploymentName, int replicas) {
        LOG.info("noop k8s scale ns={} deploy={} replicas={}", namespace, deploymentName, replicas);
    }

    @Override
    public HpaDrainResult drainHpa(String namespace, String hpaName, int minReplicas) {
        LOG.info("noop k8s drainHpa ns={} hpa={} min={}", namespace, hpaName, minReplicas);
        return hpaName == null || hpaName.isBlank() ? HpaDrainResult.SKIPPED : HpaDrainResult.PATCHED;
    }

    @Override
    public void resumeHpa(String namespace, String hpaName, String deploymentName, int minReplicas, int maxReplicas) {
        LOG.info("noop k8s resumeHpa ns={} hpa={} deploy={} min={} max={}",
                namespace, hpaName, deploymentName, minReplicas, maxReplicas);
    }

    @Override
    public PdbDrainResult drainPdb(String namespace, String pdbName) {
        LOG.info("noop k8s drainPdb ns={} pdb={}", namespace, pdbName);
        return pdbName == null || pdbName.isBlank() ? PdbDrainResult.SKIPPED : PdbDrainResult.DELETED;
    }

    @Override
    public void resumePdb(String namespace, String pdbName, String deploymentName, int minAvailable) {
        LOG.info("noop k8s resumePdb ns={} pdb={} deploy={} minAvailable={}",
                namespace, pdbName, deploymentName, minAvailable);
    }

    @Override
    public boolean waitReady(String namespace, String deploymentName, int desiredReplicas, long timeoutMs) {
        LOG.debug("noop k8s waitReady ns={} deploy={} desired={}", namespace, deploymentName, desiredReplicas);
        return true;
    }
}
