package io.ecochain.weaver.platform.application.lockfile;

import io.ecochain.weaver.platform.domain.model.LockBuildStatus;
import io.ecochain.weaver.platform.domain.model.LockFailureCode;
import io.ecochain.weaver.platform.domain.model.LockSourceKind;

import java.time.Instant;
import java.util.List;

/**
 * lockfile HTTP/应用层记录，不进入 ApiDtos
 */
public final class LockfileApi {
    public static final int AUTO_BUILD_ATTEMPTS = 3;

    public record RetryCommand(String stateDigest, int expectedAttempts) {
    }

    private LockfileApi() {
    }

    /**
     * 注册贡献的响应
     *
     * @param sourceKind 来源
     * @param sourceId 来源标识
     * @param version 版本标签
     * @param contributionDigest 该贡献 digest
     * @param stateDigest 当前并集 digest
     * @param created 是否新插入贡献行
     * @param stateChanged 并集是否变化并已发 lock.changed
     */
    public record ContributionResponse(
            String sourceKind,
            String sourceId,
            String version,
            String contributionDigest,
            String stateDigest,
            boolean created,
            boolean stateChanged
    ) {
    }

    /**
     * B2 latest 响应：content 永远当前状态；lockVersion 仅当前 digest 已 ready 时有值
     *
     * @param stateDigest 当前 digest
     * @param content 当前 YAML
     * @param status pending/building/ready/failed
     * @param lockVersion 当前 digest 的 ready 版本；否则 null
     * @param lastReadyLockVersion 最近一次作为当前目标构建成功的版本
     * @param buildAttempts 当前 digest 失败次数
     * @param lastFailureCode 最近失败码
     */
    public record LatestResponse(
            String stateDigest,
            String content,
            String status,
            Long lockVersion,
            Long lastReadyLockVersion,
            int buildAttempts,
            String lastFailureCode
    ) {
    }

    /**
     * 历史 ready 版本
     *
     * @param lockVersion Weaver 发号
     * @param stateDigest 制品 digest
     * @param content 当时 YAML
     * @param imageRef 镜像引用
     * @param createdAt 落库时间
     */
    public record VersionResponse(
            long lockVersion,
            String stateDigest,
            String content,
            String imageRef,
            Instant createdAt
    ) {
    }

    /**
     * 构建回传响应；成功时带回 Weaver 分配的 lockVersion
     *
     * @param lockVersion 已分配或幂等复用的版本；失败为 null
     * @param stateDigest 回传 digest
     * @param status ready 或 failed
     */
    public record BuildResponse(
            Long lockVersion,
            String stateDigest,
            String status
    ) {
    }

    /**
     * 事件拉取项
     *
     * @param id 游标
     * @param event lock.changed / lock.updated
     * @param stateDigest digest
     * @param lockVersion 仅 updated 有值
     * @param imageRef 仅 updated 有值
     * @param at 事件时间
     */
    public record EventResponse(
            long id,
            String event,
            String stateDigest,
            Long lockVersion,
            String imageRef,
            Instant at
    ) {
    }

    /**
     * 事件列表
     *
     * @param items 事件
     */
    public record EventListResponse(List<EventResponse> items) {
    }

    /**
     * 已解析的构建回传；请求体不含 lockVersion
     *
     * @param stateDigest 构建时的 digest
     * @param buildStatus ready 或 failed
     * @param imageRef ready 时必填
     * @param failureCode failed 时必填
     */
    public record BuildCallback(
            String stateDigest,
            LockBuildStatus buildStatus,
            String imageRef,
            LockFailureCode failureCode,
            Integer expectedAttempts
    ) {
        public BuildCallback(String stateDigest, LockBuildStatus buildStatus, String imageRef, LockFailureCode failureCode) {
            this(stateDigest, buildStatus, imageRef, failureCode, null);
        }
    }

    /**
     * 已解析的贡献请求
     *
     * @param sourceKind 来源
     * @param sourceId 来源标识
     * @param version 版本标签
     * @param lockfileText 原始 YAML
     * @param contributionDigest 贡献 digest
     */
    public record ContributionCommand(
            LockSourceKind sourceKind,
            String sourceId,
            String version,
            String lockfileText,
            String contributionDigest
    ) {
    }

}
