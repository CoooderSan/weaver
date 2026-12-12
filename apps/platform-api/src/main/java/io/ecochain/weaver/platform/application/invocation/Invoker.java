package io.ecochain.weaver.platform.application.invocation;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 调用方身份。记录与接口只暴露 id 与 subject，不含密钥。
 *
 * @param id            调用方 ID
 * @param subject       公开主体名；不含凭据
 * @param createdAt     创建时间
 * @param deploymentIds 已绑定的 Deployment；不可空
 */
public record Invoker(UUID id, String subject, Instant createdAt, List<UUID> deploymentIds) {
    /**
     * @param id            调用方 ID；不可空
     * @param subject       公开主体；1–128、无控制字符
     * @param createdAt     创建时间；不可空
     * @param deploymentIds 绑定列表；不可空，可空集合
     */
    public Invoker {
        Objects.requireNonNull(id, "id");
        InvokerSubjects.requireValid(subject);
        Objects.requireNonNull(createdAt, "createdAt");
        deploymentIds = List.copyOf(Objects.requireNonNull(deploymentIds, "deploymentIds"));
    }
}
