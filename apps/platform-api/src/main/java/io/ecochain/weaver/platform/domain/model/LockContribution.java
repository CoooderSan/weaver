package io.ecochain.weaver.platform.domain.model;

import java.time.Instant;

/**
 * 已校验通过的不可变 lock 贡献
 *
 * @param sourceKind 来源种类
 * @param sourceId 来源标识
 * @param version 不可变版本标签
 * @param lockfileText 原始 pnpm-lock.yaml 正文
 * @param contributionDigest 该贡献四字段 canonical digest
 * @param createdAt 写入时间
 */
public record LockContribution(
        LockSourceKind sourceKind,
        String sourceId,
        String version,
        String lockfileText,
        String contributionDigest,
        Instant createdAt
) {
}
