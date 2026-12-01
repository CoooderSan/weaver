package io.ecochain.weaver.platform.domain.repository;

import io.ecochain.weaver.platform.domain.model.RuntimePoolState;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Runtime ↔ K8s Deployment/HPA 绑定与池态
 */
public interface RuntimePoolWorkloadRepository {

    /** 池工作负载绑定 */
    record Workload(UUID runtimeId,
                    String namespace,
                    String deploymentName,
                    String hpaName,
                    int warmReplicas,
                    RuntimePoolState poolState,
                    int idleTtlSeconds,
                    Instant updatedAt) {
    }

    /**
     * 列出全部已登记工作负载
     *
     * @return 工作负载列表；永不为 null
     */
    List<Workload> listAll();

    /**
     * 按 runtime 读取
     *
     * @param runtimeId Runtime；不可空
     * @return 绑定
     */
    Optional<Workload> findByRuntimeId(UUID runtimeId);

    /**
     * 更新池态
     *
     * @param runtimeId Runtime；不可空
     * @param state 目标态；不可空
     * @param now 更新时刻；不可空
     */
    void updatePoolState(UUID runtimeId, RuntimePoolState state, Instant now);

    /**
     * 该 runtime 是否仍有非终态 Run（在飞保护）
     *
     * @param runtimeId Runtime；不可空
     * @return true 表示有 live Run，禁止 drain
     */
    boolean hasLiveRuns(UUID runtimeId);
}
