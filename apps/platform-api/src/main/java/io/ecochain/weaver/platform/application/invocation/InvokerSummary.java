package io.ecochain.weaver.platform.application.invocation;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 列表行。包含公开别名、绑定的 Deployment 和当前凭证末四位。
 *
 * @param id                    调用方 ID
 * @param subject               公开别名
 * @param createdAt             创建时间
 * @param boundDeploymentCount  已绑定 Deployment 数
 * @param deploymentIds         已绑定 Deployment；不可空
 * @param currentSecretLast4    当前有效凭证的末四位；可空
 * @param disabled              已禁用；已删除的 Key 不会进入列表
 */
public record InvokerSummary(UUID id, String subject, Instant createdAt, int boundDeploymentCount,
        List<UUID> deploymentIds, String currentSecretLast4, boolean disabled) {
    /**
     * @param id                   调用方 ID；不可空
     * @param subject              公开别名；1–128、无控制字符
     * @param createdAt            创建时间；不可空
     * @param boundDeploymentCount 绑定数量；与 deploymentIds 等长
     * @param deploymentIds        绑定列表；不可空
     * @param currentSecretLast4   当前有效凭证的末四位；可空
     * @param disabled             已禁用
     */
    public InvokerSummary {
        Objects.requireNonNull(id, "id");
        InvokerSubjects.requireValid(subject);
        Objects.requireNonNull(createdAt, "createdAt");
        if (boundDeploymentCount < 0) {
            throw new IllegalArgumentException("boundDeploymentCount must not be negative");
        }
        deploymentIds = List.copyOf(Objects.requireNonNull(deploymentIds, "deploymentIds"));
        if (deploymentIds.size() != boundDeploymentCount) {
            throw new IllegalArgumentException("boundDeploymentCount must match deploymentIds");
        }
    }
}
