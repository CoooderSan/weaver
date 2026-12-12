package io.ecochain.weaver.platform.application.invocation;

import org.springframework.http.HttpStatus;

import java.util.UUID;

/**
 * 调用方凭证缺失、无效或未绑定目标 Deployment 时失败封闭。
 *
 * @param status  HTTP 状态：缺失/无效为 401，已认证但未绑定为 403
 * @param message 不含密钥的说明
 * @param runId   已落库的拒绝调用链；未记录时为 null
 */
public class InvokerAccessException extends RuntimeException {
    private final HttpStatus status;
    private final UUID runId;

    /**
     * @param status  401 或 403；不可空
     * @param message 对外说明；不可空且不得含密钥
     */
    public InvokerAccessException(HttpStatus status, String message) {
        this(status, message, null);
    }

    /**
     * @param status  401 或 403；不可空
     * @param message 对外说明；不可空且不得含密钥
     * @param runId   拒绝调用对应的 Run；可空
     */
    public InvokerAccessException(HttpStatus status, String message, UUID runId) {
        super(message);
        this.status = status;
        this.runId = runId;
    }

    /**
     * @return 对应 HTTP 状态
     */
    public HttpStatus status() {
        return status;
    }

    /**
     * @return 拒绝调用链的 Run ID；尚未落链时为 null
     */
    public UUID runId() {
        return runId;
    }
}
