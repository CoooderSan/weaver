package io.ecochain.weaver.platform.application.invocation;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 调用方身份和当前凭证的末四位。
 *
 * @param id            调用方 ID
 * @param subject       公开主体名；不含凭据
 * @param createdAt     创建时间
 * @param deploymentIds 已绑定的 Deployment；不可空
 * @param currentSecretLast4 当前有效凭证的末四位；旧凭证或未签发时为空
 * @param disabled           已禁用；凭证哈希仍有效，新调用拒绝
 * @param deleted            已删除；列表不可见，凭证应已作废
 */
public record Invoker(UUID id, String subject, Instant createdAt, List<UUID> deploymentIds,
        String currentSecretLast4, boolean disabled, boolean deleted) {
    /**
     * @param id            调用方 ID；不可空
     * @param subject       公开主体；1–128、无控制字符
     * @param createdAt     创建时间；不可空
     * @param deploymentIds 绑定列表；不可空，可空集合
     * @param currentSecretLast4 当前有效凭证的末四位；可空
     * @param disabled      已禁用
     * @param deleted       已删除
     */
    public Invoker {
        Objects.requireNonNull(id, "id");
        InvokerSubjects.requireValid(subject);
        Objects.requireNonNull(createdAt, "createdAt");
        deploymentIds = List.copyOf(Objects.requireNonNull(deploymentIds, "deploymentIds"));
    }
}
