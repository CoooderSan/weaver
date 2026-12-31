package io.ecochain.weaver.platform.domain.repository;

import io.ecochain.weaver.platform.domain.model.LockContribution;
import io.ecochain.weaver.platform.domain.model.LockEventRecord;
import io.ecochain.weaver.platform.domain.model.LockEventType;
import io.ecochain.weaver.platform.domain.model.LockReadyVersion;
import io.ecochain.weaver.platform.domain.model.LockSourceKind;
import io.ecochain.weaver.platform.domain.model.LockState;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * lockfile 控制面持久化：贡献、当前状态、ready 版本、独立事件
 */
public interface LockfileRepository {
    /**
     * 事务内互斥，串行化注册与回传，避免并集与发号交错
     */
    void lockExclusive();

    /**
     * @param sourceKind 来源种类；不可空
     * @param sourceId 来源标识；不可空
     * @param version 版本标签；不可空
     * @return 已存在的贡献
     */
    Optional<LockContribution> findContribution(LockSourceKind sourceKind, String sourceId, String version);

    /**
     * 写入不可变贡献；主键冲突时返回 false 而不抛出
     *
     * @param contribution 新贡献；不可空
     * @return 是否插入成功
     */
    boolean insertContribution(LockContribution contribution);

    /**
     * @return 全部贡献，按写入顺序（id / 先登记者优先）
     */
    List<LockContribution> listContributions();

    /**
     * @return 当前单行状态；尚无贡献则为 empty
     */
    Optional<LockState> findState();

    /**
     * 插入或覆盖 id=1 的当前状态
     *
     * @param state 最新状态；不可空
     */
    void upsertState(LockState state);

    /**
     * 按 digest 记住并集 YAML；保留原文及首次修复的序列化文本
     *
     * @param stateDigest 状态 digest；不可空
     * @param content YAML；不可空
     * @param now 时间
     */
    void upsertSnapshot(String stateDigest, String content, Instant now);

    /**
     * @param stateDigest 状态 digest；不可空
     * @return 该 digest 的 YAML
     */
    Optional<String> findSnapshot(String stateDigest);

    /**
     * @return 下一个单调 lockVersion
     */
    long nextVersion();

    /**
     * @param version 新版本行；不可空
     */
    void insertVersion(LockReadyVersion version);

    /**
     * @param version Weaver 发号
     * @return 历史 ready 行
     */
    Optional<LockReadyVersion> findVersion(long version);

    /**
     * @param stateDigest 制品 digest；不可空
     * @return 已有 ready 行（幂等键）
     */
    Optional<LockReadyVersion> findVersionByDigest(String stateDigest);

    /**
     * 追加 lock_event；禁止写入 outbox_event
     *
     * @param type 事件种类
     * @param stateDigest 对应 digest
     * @param payloadJson JSON 对象文本
     * @param now 时间
     */
    void insertEvent(LockEventType type, String stateDigest, String payloadJson, Instant now);

    /**
     * @param after 已消费的最大事件 id；从 0 起拉全部
     * @return id 更大的事件，按 id 升序
     */
    List<LockEventRecord> listEventsAfter(long after);
}
