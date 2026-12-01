package io.ecochain.weaver.platform.domain.model;

import java.time.Instant;

/**
 * 成功构建落库的不可变 lockVersion 行
 *
 * @param version Weaver 单调发号
 * @param stateDigest 该制品对应的状态 digest
 * @param content 构建时的并集 YAML
 * @param imageRef 运维回传的镜像引用
 * @param createdAt 落库时间
 */
public record LockReadyVersion(
        long version,
        String stateDigest,
        String content,
        String imageRef,
        Instant createdAt
) {
}
