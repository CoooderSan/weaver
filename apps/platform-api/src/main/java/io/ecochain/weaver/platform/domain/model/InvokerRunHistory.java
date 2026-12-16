package io.ecochain.weaver.platform.domain.model;

import java.time.Instant;
import java.util.UUID;

/**
 * 一把 Key 发起的一条调用历史。不含密钥、哈希或授权明细。
 *
 * @param runId           Run ID
 * @param createdAt       调用时间
 * @param deploymentId    目标 Deployment
 * @param deploymentName  目标 Deployment 名称
 * @param runStatus       小写 Run 状态
 * @param outcome         {@code succeeded}、{@code failed}、{@code denied} 或 {@code pending}
 */
public record InvokerRunHistory(
        UUID runId,
        Instant createdAt,
        UUID deploymentId,
        String deploymentName,
        String runStatus,
        String outcome) {
}
