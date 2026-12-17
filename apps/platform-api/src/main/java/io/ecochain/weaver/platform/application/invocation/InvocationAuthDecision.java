package io.ecochain.weaver.platform.application.invocation;

import org.springframework.http.HttpStatus;

/**
 * 外部调用 Deployment 时的凭证门禁结果。不含密钥。
 *
 * @param allowed       是否允许创建并派发 Run
 * @param status        拒绝时的 HTTP 状态；允许时为 null
 * @param reason        链上匹配原因：bound / missing-credential / invalid-credential / not-bound / invoker-disabled / invoker-deleted
 * @param clientMessage 对外说明；允许时为 null，且不得含密钥
 * @param invoker       已认证调用方；缺失或无效凭证时为 null
 */
public record InvocationAuthDecision(
        boolean allowed,
        HttpStatus status,
        String reason,
        String clientMessage,
        Invoker invoker) {

    public static final String REASON_BOUND = "bound";
    public static final String REASON_MISSING = "missing-credential";
    public static final String REASON_INVALID = "invalid-credential";
    public static final String REASON_NOT_BOUND = "not-bound";
    public static final String REASON_DISABLED = "invoker-disabled";
    public static final String REASON_DELETED = "invoker-deleted";

    /**
     * @param invoker 已绑定的调用方；不可空
     * @return 放行决定
     */
    public static InvocationAuthDecision allow(Invoker invoker) {
        if (invoker == null) {
            throw new IllegalArgumentException("allowed decision requires invoker");
        }
        return new InvocationAuthDecision(true, null, REASON_BOUND, null, invoker);
    }

    /**
     * @param status        401 或 403；不可空
     * @param reason        链上原因；不可空
     * @param clientMessage 对外说明；不可空
     * @param invoker       已认证但未绑定的调用方；缺失/无效时为 null
     * @return 拒绝决定
     */
    public static InvocationAuthDecision deny(HttpStatus status, String reason, String clientMessage, Invoker invoker) {
        if (status == null || reason == null || reason.isBlank() || clientMessage == null || clientMessage.isBlank()) {
            throw new IllegalArgumentException("deny decision requires status, reason and clientMessage");
        }
        return new InvocationAuthDecision(false, status, reason, clientMessage, invoker);
    }
}
