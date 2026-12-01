package io.ecochain.weaver.platform.domain.model;

import java.time.Instant;

/**
 * lock_event 行；payload 已是给 operator 的 JSON 对象文本
 *
 * @param id 单调事件游标
 * @param type lock.changed 或 lock.updated
 * @param stateDigest 事件对应 digest
 * @param payloadJson JSON 对象文本
 * @param createdAt 写入时间
 */
public record LockEventRecord(
        long id,
        LockEventType type,
        String stateDigest,
        String payloadJson,
        Instant createdAt
) {
}
