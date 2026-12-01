package io.ecochain.weaver.platform.infrastructure.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionRequest;

/**
 * 将 Deployment sibling mcpServers 写入 runtime RunSubmit 载荷
 * <p>
 * 不触碰 exact-4 configuration；omit/[] 不写字段。secretRef 以引用名透传，
 * 不在此解析为明文
 */
public final class RuntimeDispatchMcpServers {
    private RuntimeDispatchMcpServers() {
    }

    /**
     * 当 dispatch 含非空 mcpServers 终值时写入 body.mcpServers
     *
     * @param body RunSubmit JSON 对象；不可为 null
     * @param dispatch 执行快照；不可为 null
     * @param json Jackson；不可为 null
     */
    public static void putSibling(ObjectNode body, RuntimeExecutionRequest dispatch, ObjectMapper json) {
        if (body == null || dispatch == null || json == null) {
            throw new IllegalArgumentException("body, dispatch and json are required");
        }
        if (!dispatch.hasRemoteMcpServers()) {
            return;
        }
        try {
            JsonNode servers = json.readTree(dispatch.mcpServersJson());
            if (!servers.isArray() || servers.isEmpty()) {
                return;
            }
            body.set("mcpServers", servers);
        } catch (Exception failure) {
            throw new IllegalStateException("Invalid persisted mcpServers for dispatch", failure);
        }
    }
}
