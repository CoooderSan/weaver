package io.ecochain.weaver.platform.application.remotemcp;

/**
 * Resolves Deployment mcpServers auth.secretRef coordinates without exposing plaintext to projections
 * <p>
 * Intent open question #1 MVP choice: refs use pattern {@code weaver/mcp/...} (or any matching
 * {@code ^[a-z0-9][a-z0-9._/-]{0,127}$}) and must be present in the operator-configured registry
 *
 * @param secretRef secret coordinate; non-null, non-blank when called
 * @return true when the ref exists and can be resolved at publish time
 */
@FunctionalInterface
public interface RemoteMcpSecretResolver {
    /**
     * 判断 secretRef 在发布门禁时是否可解析
     *
     * @param secretRef 引用名，非空
     * @return 可解析为 true；缺失或非法为 false
     */
    boolean isResolvable(String secretRef);
}
