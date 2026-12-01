package io.ecochain.weaver.platform.domain.repository;

import io.ecochain.weaver.platform.domain.model.ConversationReclaimState;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 会话池旁表：reclaimState + sticky + 可选会话级 idle TTL 覆盖
 */
public interface ConversationPoolStateRepository {

    /** 会话旁表快照 */
    record Snapshot(UUID conversationId,
                    ConversationReclaimState reclaimState,
                    String stickyReplicaId,
                    String stickyEndpoint,
                    Instant stickyUpdatedAt,
                    Integer idleTtlSeconds,
                    Instant updatedAt) {
    }

    /**
     * 读取旁表；缺行视为 hot 且无 sticky / 无 invoke TTL
     *
     * @param conversationId 会话 ID；不可空
     * @return 快照；永不为空语义由实现保证缺省 HOT
     */
    Snapshot getOrDefault(UUID conversationId);

    /**
     * 写入 reclaim 态
     *
     * @param conversationId 会话 ID；不可空
     * @param state 目标态；不可空
     * @param now 更新时刻；不可空
     */
    void setReclaimState(UUID conversationId, ConversationReclaimState state, Instant now);

    /**
     * 写入会话级 idle TTL invoke 覆盖（TC-01）
     *
     * @param conversationId 会话 ID；不可空
     * @param idleTtlSeconds 覆盖秒数；不可空，须在 [60, 604800]
     * @param now 更新时刻；不可空
     */
    void setIdleTtlSeconds(UUID conversationId, int idleTtlSeconds, Instant now);

    /**
     * 钉住 sticky；热期内复用
     *
     * @param conversationId 会话 ID；不可空
     * @param replicaId 副本身份；可空表示只清
     * @param endpoint 副本直连 endpoint；可空
     * @param now 更新时刻；不可空
     */
    void pinSticky(UUID conversationId, String replicaId, String endpoint, Instant now);

    /**
     * 清除 sticky（副本 NotReady / 消失后的改挂前置）
     *
     * @param conversationId 会话 ID；不可空
     * @param now 更新时刻；不可空
     */
    void clearSticky(UUID conversationId, Instant now);

    /**
     * 清除某 runtime 下全部开放会话的 sticky（冷池 Pod IP 失效后的冷续前置）
     *
     * @param runtimeId Runtime；不可空
     * @param now 更新时刻；不可空
     * @return 影响行数
     */
    int clearStickyForRuntime(UUID runtimeId, Instant now);

    /**
     * 列出已超 idle TTL 且仍为 hot 的会话（按 runtime 聚合回收）
     *
     * @param runtimeId Runtime；不可空
     * @param idleBefore last_active_at 早于该时刻视为 idle；不可空
     * @param limit 上限；≥1
     * @return 会话 ID 列表
     */
    List<UUID> listIdleHotConversations(UUID runtimeId, Instant idleBefore, int limit);

    /**
     * 将某 runtime 下全部非 CLOSED 会话标为同一 reclaim 态
     *
     * @param runtimeId Runtime；不可空
     * @param state 目标态；不可空
     * @param now 更新时刻；不可空
     * @return 影响行数
     */
    int markRuntimeConversations(UUID runtimeId, ConversationReclaimState state, Instant now);

    /**
     * 可选读取已有 sticky
     *
     * @param conversationId 会话 ID；不可空
     * @return sticky 快照
     */
    Optional<Snapshot> find(UUID conversationId);

    /**
     * 是否存在 last_active_at ≥ since 的非 CLOSED 会话
     *
     * @param runtimeId Runtime；不可空
     * @param since 活跃下界（含）；不可空
     * @return true 表示池内仍有热会话，禁止整池 drain
     */
    boolean hasActiveSince(UUID runtimeId, Instant since);

    /**
     * 是否存在仍落在各自生效 idle TTL 窗口内的开放会话（TC-01：会话覆盖优先于 workload 缺省）
     *
     * @param runtimeId Runtime；不可空
     * @param workloadIdleTtlSeconds workload 缺省 TTL（秒）；[60, 604800]
     * @param now 扫描时刻；不可空
     * @return true 表示仍有会话未到期，禁止整池 drain
     */
    boolean hasConversationInsideIdleWindow(UUID runtimeId, int workloadIdleTtlSeconds, Instant now);
}
