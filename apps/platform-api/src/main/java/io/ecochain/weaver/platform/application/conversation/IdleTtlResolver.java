package io.ecochain.weaver.platform.application.conversation;

import io.ecochain.weaver.platform.domain.model.IdleTtlSource;
import io.ecochain.weaver.platform.domain.repository.ConversationPoolStateRepository;
import io.ecochain.weaver.platform.domain.repository.RuntimePoolWorkloadRepository;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * 解析会话生效 idle TTL（Q1：invoke &gt; workload &gt; 平台缺省）
 */
public final class IdleTtlResolver {
    /** 平台缺省 idle TTL（秒）；与 runtime_pool_workload 列 DEFAULT 对齐 */
    public static final int PLATFORM_DEFAULT_SECONDS = 1800;
    /** invoke / workload 允许的下限（秒） */
    public static final int MIN_SECONDS = 60;
    /** invoke / workload 允许的上限（秒）= 7 天 */
    public static final int MAX_SECONDS = 604_800;

    private IdleTtlResolver() {
    }

    /**
     * 生效 idle TTL 与来源
     *
     * @param seconds 生效秒数；[MIN_SECONDS, MAX_SECONDS]
     * @param source 来源；不可空
     */
    public record Effective(int seconds, IdleTtlSource source) {
        /**
         * @param seconds 生效秒数
         * @param source 来源；不可空
         */
        public Effective {
            Objects.requireNonNull(source, "source");
            if (seconds < MIN_SECONDS || seconds > MAX_SECONDS) {
                throw new IllegalArgumentException("idle ttl out of range");
            }
        }
    }

    /**
     * 校验创建请求中的 invoke 覆盖值
     *
     * @param idleTtlSeconds 调用方传入；不可空语义由调用方保证已解析
     * @return 合法秒数
     * @throws IllegalArgumentException 越界
     */
    public static int requireValidOverride(int idleTtlSeconds) {
        if (idleTtlSeconds < MIN_SECONDS || idleTtlSeconds > MAX_SECONDS) {
            throw new IllegalArgumentException(
                    "idleTtlSeconds must be between " + MIN_SECONDS + " and " + MAX_SECONDS);
        }
        return idleTtlSeconds;
    }

    /**
     * 按旁表覆盖与 workload 缺省解析生效值
     *
     * @param conversationId 会话；不可空
     * @param runtimeId Runtime；不可空
     * @param poolStates 旁表；不可空
     * @param workloads 工作负载；不可空
     * @return 生效 TTL
     */
    public static Effective resolve(UUID conversationId,
                                    UUID runtimeId,
                                    ConversationPoolStateRepository poolStates,
                                    RuntimePoolWorkloadRepository workloads) {
        Objects.requireNonNull(conversationId, "conversationId");
        Objects.requireNonNull(runtimeId, "runtimeId");
        Objects.requireNonNull(poolStates, "poolStates");
        Objects.requireNonNull(workloads, "workloads");
        Integer invoke = poolStates.getOrDefault(conversationId).idleTtlSeconds();
        if (invoke != null) {
            return new Effective(invoke, IdleTtlSource.INVOKE);
        }
        Optional<RuntimePoolWorkloadRepository.Workload> workload = workloads.findByRuntimeId(runtimeId);
        if (workload.isPresent()) {
            return new Effective(workload.get().idleTtlSeconds(), IdleTtlSource.WORKLOAD);
        }
        return new Effective(PLATFORM_DEFAULT_SECONDS, IdleTtlSource.PLATFORM);
    }
}
