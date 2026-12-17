package io.ecochain.weaver.platform.application.invocation;

import java.util.Locale;

/**
 * 一把 Key 发起的 Run 在调用历史上的三态。
 *
 * <p>无权限是鉴权拒绝（{@code authorization.decision=deny}），包括未绑定、解绑后再调、
 * 作废或无效密钥。失败只表示鉴权已经通过，而这次 Run 自己没跑成（failed 或 cancelled）。
 * 成功表示鉴权通过且 Run 成功。尚未终态的已放行 Run 记为 pending，不改写成失败。</p>
 */
public final class InvokerRunOutcome {
    public static final String SUCCEEDED = "succeeded";
    public static final String FAILED = "failed";
    public static final String DENIED = "denied";
    public static final String PENDING = "pending";

    private InvokerRunOutcome() {
    }

    /**
     * An unattributed denial still has an outcome on the Run. Other unattributed Runs use lifecycle status.
     */
    public static String forRun(boolean attributed, String authorizationDecision, String runStatus) {
        return attributed || "deny".equals(authorizationDecision) ? of(authorizationDecision, runStatus) : null;
    }

    /**
     * 由落库的授权决定和 Run 状态得出历史三态。
     *
     * @param authorizationDecision 证据里的 authorization.decision；可空表示没有拒绝快照
     * @param runStatus             Run 状态，大小写不敏感；可空
     * @return succeeded、failed、denied 或 pending
     */
    public static String of(String authorizationDecision, String runStatus) {
        if ("deny".equals(authorizationDecision)) {
            return DENIED;
        }
        String status = runStatus == null ? "" : runStatus.toLowerCase(Locale.ROOT);
        return switch (status) {
            case "succeeded" -> SUCCEEDED;
            case "failed", "cancelled" -> FAILED;
            default -> PENDING;
        };
    }
}
