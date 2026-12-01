package io.ecochain.weaver.platform.infrastructure.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.ecochain.weaver.platform.application.runtime.RuntimeBindingAuthority;
import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionRequest;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * weaver-000062：dispatch 载荷 sibling mcpServers 透传行为
 */
class RuntimeDispatchMcpServersTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void omitsSiblingWhenMcpServersAbsentOrEmpty() {
        ObjectNode body = json.createObjectNode();
        RuntimeDispatchMcpServers.putSibling(body, request(null), json);
        assertThat(body.has("mcpServers")).isFalse();

        body = json.createObjectNode();
        RuntimeDispatchMcpServers.putSibling(body, request("[]"), json);
        assertThat(body.has("mcpServers")).isFalse();
    }

    @Test
    void putsSiblingWithoutTouchingConfiguration() throws Exception {
        String servers = "["
                + "{\"id\":\"metrics-report\",\"transport\":\"streamable-http\","
                + "\"url\":\"https://mcp.example.internal/metrics-report\","
                + "\"auth\":{\"secretRef\":\"weaver/mcp/metrics-report-token\"},"
                + "\"toolAllowlist\":[\"metrics.get_summary\"]}]";
        ObjectNode body = json.createObjectNode();
        body.put("configuration", "must-not-be-used");
        RuntimeExecutionRequest dispatch = request(servers);
        RuntimeDispatchMcpServers.putSibling(body, dispatch, json);

        assertThat(body.path("mcpServers").isArray()).isTrue();
        assertThat(body.path("mcpServers")).hasSize(1);
        assertThat(body.path("mcpServers").get(0).path("auth").path("secretRef").asText())
                .isEqualTo("weaver/mcp/metrics-report-token");
        assertThat(body.path("mcpServers").toString()).doesNotContain("Bearer");
        assertThat(body.path("configuration").asText()).isEqualTo("must-not-be-used");
        assertThat(dispatch.configurationJson()).isEqualTo("{}");
    }

    private static RuntimeExecutionRequest request(String mcpServersJson) {
        return new RuntimeExecutionRequest(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "{\"resourceId\":\"wh-1\"}", "http://runtime.example", "oci://agent:1",
                "sha256:" + "a".repeat(64), "{}", "{}", 0, 1, null,
                RuntimeBindingAuthority.DURABLE_EXECUTION_PORT, mcpServersJson);
    }
}
