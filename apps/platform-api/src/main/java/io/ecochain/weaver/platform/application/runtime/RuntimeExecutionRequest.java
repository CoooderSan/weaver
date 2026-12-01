package io.ecochain.weaver.platform.application.runtime;

import java.util.Objects;
import java.util.UUID;

/**
 * Immutable provider-neutral input for starting one runtime execution.
 *
 * <p>The control plane owns this snapshot. Provider adapters must not depend on
 * persistence DTOs or another provider's SDK types.</p>
 *
 * <p>{@code mcpServersJson} is an optional sibling of exact-4 {@code configurationJson}
 * (weaver-000062). Null or blank means omit remote mount on the wire.</p>
 */
public record RuntimeExecutionRequest(
        UUID runId,
        UUID deploymentRevisionId,
        UUID agentVersionId,
        UUID runtimeId,
        String inputJson,
        String runtimeEndpoint,
        String artifactUri,
        String artifactDigest,
        String manifestJson,
        String configurationJson,
        long runStateVersion,
        long fencingToken,
        String existingExecutionId,
        RuntimeBindingAuthority bindingAuthority,
        String mcpServersJson,
        UUID conversationId,
        String agentDocumentCanonical) {

    /** 兼容既有构造：带 remote MCP sibling，尚无会话身份。 */
    public RuntimeExecutionRequest(
            UUID runId,
            UUID deploymentRevisionId,
            UUID agentVersionId,
            UUID runtimeId,
            String inputJson,
            String runtimeEndpoint,
            String artifactUri,
            String artifactDigest,
            String manifestJson,
            String configurationJson,
            long runStateVersion,
            long fencingToken,
            String existingExecutionId,
            RuntimeBindingAuthority bindingAuthority,
            String mcpServersJson) {
        this(runId, deploymentRevisionId, agentVersionId, runtimeId, inputJson, runtimeEndpoint,
                artifactUri, artifactDigest, manifestJson, configurationJson, runStateVersion,
                fencingToken, existingExecutionId, bindingAuthority, mcpServersJson, null, null);
    }

    /** 兼容既有构造：带会话身份，尚无 agent 文档。 */
    public RuntimeExecutionRequest(
            UUID runId,
            UUID deploymentRevisionId,
            UUID agentVersionId,
            UUID runtimeId,
            String inputJson,
            String runtimeEndpoint,
            String artifactUri,
            String artifactDigest,
            String manifestJson,
            String configurationJson,
            long runStateVersion,
            long fencingToken,
            String existingExecutionId,
            RuntimeBindingAuthority bindingAuthority,
            String mcpServersJson,
            UUID conversationId) {
        this(runId, deploymentRevisionId, agentVersionId, runtimeId, inputJson, runtimeEndpoint,
                artifactUri, artifactDigest, manifestJson, configurationJson, runStateVersion,
                fencingToken, existingExecutionId, bindingAuthority, mcpServersJson, conversationId, null);
    }

    /**
     * 兼容既有构造：无 remote MCP 挂载 sibling
     *
     * @param runId Run ID
     * @param deploymentRevisionId Revision ID
     * @param agentVersionId Agent Version ID
     * @param runtimeId Runtime ID
     * @param inputJson Run input JSON
     * @param runtimeEndpoint Runtime endpoint
     * @param artifactUri Artifact URI
     * @param artifactDigest Artifact digest
     * @param manifestJson Manifest JSON
     * @param configurationJson Exact-4 policy JSON（不得塞入 mcpServers）
     * @param runStateVersion State version；≥0
     * @param fencingToken Fencing token；≥1
     * @param existingExecutionId 既有 execution 身份；可空
     * @param bindingAuthority Binding authority
     */
    public RuntimeExecutionRequest(
            UUID runId,
            UUID deploymentRevisionId,
            UUID agentVersionId,
            UUID runtimeId,
            String inputJson,
            String runtimeEndpoint,
            String artifactUri,
            String artifactDigest,
            String manifestJson,
            String configurationJson,
            long runStateVersion,
            long fencingToken,
            String existingExecutionId,
            RuntimeBindingAuthority bindingAuthority) {
        this(runId, deploymentRevisionId, agentVersionId, runtimeId, inputJson, runtimeEndpoint,
                artifactUri, artifactDigest, manifestJson, configurationJson, runStateVersion,
                fencingToken, existingExecutionId, bindingAuthority, null, null, null);
    }

    public RuntimeExecutionRequest {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(deploymentRevisionId, "deploymentRevisionId");
        Objects.requireNonNull(agentVersionId, "agentVersionId");
        Objects.requireNonNull(runtimeId, "runtimeId");
        Objects.requireNonNull(bindingAuthority, "bindingAuthority");
        requireText(inputJson, "inputJson");
        requireText(runtimeEndpoint, "runtimeEndpoint");
        requireText(artifactUri, "artifactUri");
        requireText(artifactDigest, "artifactDigest");
        requireText(manifestJson, "manifestJson");
        requireText(configurationJson, "configurationJson");
        if (runStateVersion < 0) {
            throw new IllegalArgumentException("runStateVersion must not be negative");
        }
        if (fencingToken < 1) {
            throw new IllegalArgumentException("fencingToken must be positive");
        }
        if (existingExecutionId != null && (existingExecutionId.isBlank()
                || existingExecutionId.length() > 255
                || existingExecutionId.codePoints().anyMatch(Character::isISOControl))) {
            throw new IllegalArgumentException("existingExecutionId is not a bounded printable value");
        }
        // agent 文档允许 null；非空时只做边界检查，语义校验（digest 与准入一致）由 runtime 侧完成
        if (agentDocumentCanonical != null && (agentDocumentCanonical.isBlank()
                || agentDocumentCanonical.length() > 4_194_304)) {
            throw new IllegalArgumentException("agentDocumentCanonical is not a bounded document");
        }
        // mcpServersJson 允许 null；非空时仅做边界检查，语义校验已在准入期完成
        if (mcpServersJson != null && (mcpServersJson.length() > 1_048_576
                || mcpServersJson.codePoints().anyMatch(ch -> ch < 0x20 && ch != '\n' && ch != '\r' && ch != '\t'))) {
            throw new IllegalArgumentException("mcpServersJson is not a bounded printable value");
        }
    }

    /**
     * 是否应在 dispatch 载荷上携带 mcpServers sibling
     *
     * @return true 表示非空终值需要透传
     */
    /** 是否携带已准入的 agent 文档；null 表示该 Run 不绑定 agent。 */
    public boolean hasAgentDocument() {
        return agentDocumentCanonical != null && !agentDocumentCanonical.isBlank();
    }

    public boolean hasRemoteMcpServers() {
        if (mcpServersJson == null) {
            return false;
        }
        String trimmed = mcpServersJson.trim();
        return !trimmed.isEmpty() && !"[]".equals(trimmed) && !"null".equals(trimmed);
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
    }
}
