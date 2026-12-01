package io.ecochain.weaver.platform.application.pool;

/**
 * 控制面对目标 Deployment / HPA 的最小操作面（无 kube-scheduler / JobPilot）
 */
public interface KubernetesWorkloadClient {

    /**
     * 读取 Deployment 期望副本数
     *
     * @param namespace 命名空间；不可空
     * @param deploymentName Deployment 名；不可空
     * @return 期望副本数；对象不存在时抛错
     */
    int readDesiredReplicas(String namespace, String deploymentName);

    /**
     * scale Deployment
     *
     * @param namespace 命名空间；不可空
     * @param deploymentName Deployment 名；不可空
     * @param replicas 目标副本；≥0
     */
    void scaleDeployment(String namespace, String deploymentName, int replicas);

    /**
     * 将 HPA minReplicas 压到目标值；若集群拒 min=0 则删除 HPA（G-B 备用）
     *
     * @param namespace 命名空间；不可空
     * @param hpaName HPA 名；可空表示跳过
     * @param minReplicas 目标 min；≥0
     * @return 操作结果说明
     */
    HpaDrainResult drainHpa(String namespace, String hpaName, int minReplicas);

    /**
     * 恢复或重建 HPA 的 minReplicas
     *
     * @param namespace 命名空间；不可空
     * @param hpaName HPA 名；可空表示跳过
     * @param deploymentName 关联 Deployment；不可空（重建时需要）
     * @param minReplicas 温池 min；≥1
     * @param maxReplicas 温池 max；≥min
     */
    void resumeHpa(String namespace, String hpaName, String deploymentName, int minReplicas, int maxReplicas);

    /**
     * drain 前松/删 PDB，避免 minAvailable 挡住整池 scale→0（PDB-AUTO / Q4-TC-21）
     *
     * <p>Shape A 约定 PDB 名与 Deployment 同名；不存在时跳过。</p>
     *
     * @param namespace 命名空间；不可空
     * @param pdbName PDB 名；可空表示跳过
     * @return 操作结果说明
     */
    PdbDrainResult drainPdb(String namespace, String pdbName);

    /**
     * 冷续后恢复 PDB（不存在则按温池 minAvailable=1 + app=deployment 选择器重建）
     *
     * @param namespace 命名空间；不可空
     * @param pdbName PDB 名；可空表示跳过
     * @param deploymentName 关联 Deployment（作 selector app 标签）；不可空
     * @param minAvailable 温池 PDB minAvailable；≥1
     */
    void resumePdb(String namespace, String pdbName, String deploymentName, int minAvailable);

    /**
     * 等待 Deployment 就绪副本达到期望
     *
     * @param namespace 命名空间；不可空
     * @param deploymentName Deployment 名；不可空
     * @param desiredReplicas 期望就绪数；≥0
     * @param timeoutMs 超时毫秒；≥1
     * @return true 表示在预算内就绪
     */
    boolean waitReady(String namespace, String deploymentName, int desiredReplicas, long timeoutMs);

    /** HPA drain 路径结果 */
    enum HpaDrainResult {
        /** 已 patch minReplicas */
        PATCHED,
        /** 集群拒 min=0，已删除 HPA */
        DELETED,
        /** 无 HPA 名，跳过 */
        SKIPPED
    }

    /** PDB drain 路径结果 */
    enum PdbDrainResult {
        /** 已删除 PDB，放行 scale→0 */
        DELETED,
        /** 对象本就不存在 */
        MISSING,
        /** 无 PDB 名，跳过 */
        SKIPPED
    }
}
