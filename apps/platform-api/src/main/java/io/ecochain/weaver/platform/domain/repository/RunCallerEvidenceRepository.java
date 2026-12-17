package io.ecochain.weaver.platform.domain.repository;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Run 调用方证据的 write-once 存储
 */
public interface RunCallerEvidenceRepository {
    /**
     * 写入调用方证据；同一 Run 仅允许一次
     *
     * @param runId      Run ID；不可空
     * @param evidenceJson 非密 JSON 对象文本；不可空
     * @param createdAt  写入时间
     */
    void insert(UUID runId, String evidenceJson, Instant createdAt);

    /**
     * 读取调用方证据
     *
     * @param runId Run ID
     * @return 证据 JSON；缺失时 empty
     */
    Optional<String> find(UUID runId);

    /**
     * 读取授权决定和调用方身份。Key 仍在时用当前别名；已删除时用落库时的别名，不要求 Key 仍可列出。
     */
    Optional<Invocation> findInvocation(UUID runId);

    record Invocation(UUID invokerId, String invokerSubject, String decision) {}
}
