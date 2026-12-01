package io.ecochain.weaver.platform.domain.model;

import java.time.Instant;

/**
 * 单行当前 lock 状态；content 永远是最新并集，与 lastReadyVersion 解耦
 *
 * @param stateDigest 当前并集 digest
 * @param content 当前并集 YAML
 * @param status 队列状态
 * @param lastReadyVersion 最近一次成功构建的版本；从未成功则为 null
 * @param buildAttempts 当前 digest 的连续失败次数
 * @param lastFailureCode 最近一次失败码
 * @param updatedAt 更新时间
 */
public record LockState(
        String stateDigest,
        String content,
        LockQueueStatus status,
        Long lastReadyVersion,
        int buildAttempts,
        LockFailureCode lastFailureCode,
        Instant updatedAt
) {
    /**
     * 当前 digest 构建成功：status=ready，lastReady 指向新版本，清空失败计数
     *
     * @param version Weaver 刚分配的 lockVersion
     * @param now 更新时间
     * @return 新状态
     */
    public LockState ready(long version, Instant now) {
        return new LockState(stateDigest, content, LockQueueStatus.READY, version, 0, null, now);
    }

    /**
     * 漂移成功：保留当前（新）digest/content，只推进 lastReady，并把当前置回 pending
     *
     * @param readyVersion 本次回传 digest 对应的新 lockVersion
     * @param now 更新时间
     * @return 当前仍指向漂移后状态的 pending 行
     */
    public LockState driftReady(long readyVersion, Instant now) {
        return new LockState(stateDigest, content, LockQueueStatus.PENDING, readyVersion, 0, null, now);
    }

    /**
     * 当前 digest 构建失败：不落 lockVersion，累计 attempts
     *
     * @param attempts 更新后的失败次数
     * @param failureCode builder 失败码
     * @param now 更新时间
     * @return failed 状态
     */
    public LockState failed(int attempts, LockFailureCode failureCode, Instant now) {
        return new LockState(stateDigest, content, LockQueueStatus.FAILED, lastReadyVersion, attempts, failureCode, now);
    }
}
