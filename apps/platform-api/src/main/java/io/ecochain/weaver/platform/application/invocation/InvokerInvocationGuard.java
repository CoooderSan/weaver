package io.ecochain.weaver.platform.application.invocation;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * HTTP 创建 Run 必须携带调用方凭证，并检查已绑定目标 Deployment。
 * invocation key 仍只是地址，不能顶替这把凭证。
 */
@Component
public class InvokerInvocationGuard {
    public static final String HEADER = "X-Weaver-Invoker-Credential";

    private final InvokerService invokers;

    /**
     * @param invokers 凭证解析与绑定；不可空
     */
    public InvokerInvocationGuard(InvokerService invokers) {
        this.invokers = invokers;
    }

    /**
     * 读取请求头中的凭证，认证后确认已绑定。
     *
     * @param request      HTTP 请求；不可空
     * @param deploymentId 将要创建 Run 的 Deployment
     * @return 已认证且已绑定的调用方
     */
    public Invoker requireBound(HttpServletRequest request, UUID deploymentId) {
        InvocationAuthDecision decision = evaluate(request, deploymentId);
        if (!decision.allowed()) {
            throw new InvokerAccessException(decision.status(), decision.clientMessage());
        }
        return decision.invoker();
    }

    /**
     * 评估外部调用 Deployment 的凭证门禁，不抛异常，便于拒绝时仍落链。
     *
     * @param request      HTTP 请求；不可空
     * @param deploymentId 目标 Deployment；不可空
     * @return 放行或拒绝决定；拒绝原因不含密钥
     */
    public InvocationAuthDecision evaluate(HttpServletRequest request, UUID deploymentId) {
        String secret = request.getHeader(HEADER);
        if (secret == null || secret.isBlank()) {
            return InvocationAuthDecision.deny(HttpStatus.UNAUTHORIZED, InvocationAuthDecision.REASON_MISSING,
                    "invoker credential required", null);
        }
        String trimmed = secret.trim();
        Invoker invoker;
        try {
            invoker = invokers.authenticate(trimmed);
        } catch (InvokerAccessException failure) {
            // 作废或已删除的密钥仍能归到这把 Key，历史记无权限；对外仍是同一句 401。
            Invoker known = invokers.identify(trimmed).orElse(null);
            if (known != null && known.deleted()) {
                return InvocationAuthDecision.deny(HttpStatus.UNAUTHORIZED, InvocationAuthDecision.REASON_DELETED,
                        "invoker credential required", known);
            }
            return InvocationAuthDecision.deny(HttpStatus.UNAUTHORIZED, InvocationAuthDecision.REASON_INVALID,
                    "invoker credential required", known);
        }
        if (invoker.deleted()) {
            return InvocationAuthDecision.deny(HttpStatus.UNAUTHORIZED, InvocationAuthDecision.REASON_DELETED,
                    "invoker credential required", invoker);
        }
        // 整条已禁用是 401，先于绑定检查，避免未绑定的禁用 Key 变成 403。
        if (invoker.disabled()) {
            return InvocationAuthDecision.deny(HttpStatus.UNAUTHORIZED, InvocationAuthDecision.REASON_DISABLED,
                    "invoker credential required", invoker);
        }
        if (!invokers.isBound(invoker.id(), deploymentId)) {
            return InvocationAuthDecision.deny(HttpStatus.FORBIDDEN, InvocationAuthDecision.REASON_NOT_BOUND,
                    "invoker is not bound to this deployment", invoker);
        }
        return InvocationAuthDecision.allow(invoker);
    }
}
