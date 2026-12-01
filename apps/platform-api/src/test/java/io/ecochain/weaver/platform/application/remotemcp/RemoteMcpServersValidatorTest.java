package io.ecochain.weaver.platform.application.remotemcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/**
 * weaver-000062：schema / deny-all / omit / secret projection fail-closed 行为
 */
class RemoteMcpServersValidatorTest {
    private final ObjectMapper json = new ObjectMapper();
    private final RemoteMcpServersValidator validator =
            new RemoteMcpServersValidator(new ConfiguredRemoteMcpSecretResolver(Set.of("weaver/mcp/metrics-report-token")));

    @Test
    void omitsRemoteMountWhenMcpServersAbsentOrEmpty() throws Exception {
        ArrayNode slots = json.createArrayNode().add(slot("metrics-report", false));
        assertThat(validator.validateAndNormalize(null, slots)).isEmpty();
        assertThat(validator.validateAndNormalize(json.createArrayNode(), slots)).isEmpty();
    }

    @Test
    void denyAllAllowlistIsAccepted() throws Exception {
        ArrayNode slots = json.createArrayNode().add(slot("metrics-report", true));
        ObjectNode server = server("metrics-report", json.createArrayNode());
        ArrayNode normalized = validator.validateAndNormalize(json.createArrayNode().add(server), slots);
        assertThat(normalized).hasSize(1);
        assertThat(normalized.get(0).path("toolAllowlist")).isEmpty();
    }

    @Test
    void rejectsUnknownTransportAndEmptyAuth() throws Exception {
        ArrayNode slots = json.createArrayNode().add(slot("metrics-report", false));
        ObjectNode badTransport = server("metrics-report", json.createArrayNode().add("metrics.get_summary"));
        badTransport.put("transport", "sse");
        assertThatThrownBy(() -> validator.validateAndNormalize(json.createArrayNode().add(badTransport), slots))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("streamable-http");

        ObjectNode emptyAuth = server("metrics-report", json.createArrayNode().add("metrics.get_summary"));
        emptyAuth.set("auth", json.createObjectNode());
        assertThatThrownBy(() -> validator.validateAndNormalize(json.createArrayNode().add(emptyAuth), slots))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("secretRef");
    }

    @Test
    void rejectsUnresolvableSecretRefAndProjectsWithoutPlaintext() throws Exception {
        ArrayNode slots = json.createArrayNode().add(slot("metrics-report", false));
        ObjectNode missing = server("metrics-report", json.createArrayNode().add("metrics.get_summary"));
        ((ObjectNode) missing.get("auth")).put("secretRef", "weaver/mcp/missing");
        assertThatThrownBy(() -> validator.validateAndNormalize(json.createArrayNode().add(missing), slots))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not resolvable");

        ObjectNode ok = server("metrics-report", json.createArrayNode().add("metrics.get_summary"));
        ArrayNode stored = validator.validateAndNormalize(json.createArrayNode().add(ok), slots);
        ArrayNode projected = validator.projectSafe(stored);
        assertThat(projected.get(0).path("auth").path("secretRef").asText()).isEqualTo("weaver/mcp/metrics-report-token");
        assertThat(projected.get(0).path("auth").path("secretConfigured").asBoolean()).isTrue();
        assertThat(projected.get(0).path("auth").path("headerNames").get(0).asText()).isEqualTo("X-Client-Id");
        assertThat(projected.get(0).path("auth").path("headersConfigured").asBoolean()).isTrue();
        // Safe 投影不得回显 header 值
        assertThat(projected.get(0).path("auth").has("headers")).isFalse();
        assertThat(projected.toString()).doesNotContain("metrics-work-efficiency")
                .doesNotContain("Bearer").doesNotContain("password");
    }

    @Test
    void rejectsUrlUserinfo() throws Exception {
        ArrayNode slots = json.createArrayNode().add(slot("metrics-report", false));
        ObjectNode server = server("metrics-report", json.createArrayNode().add("metrics.get_summary"));
        server.put("url", "https://user:pass@mcp.example.internal/metrics-report");
        assertThatThrownBy(() -> validator.validateAndNormalize(json.createArrayNode().add(server), slots))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("userinfo");
    }

    @Test
    void projectSafeStripsUserinfoFromLegacyUrl() {
        ObjectNode dirty = json.createObjectNode()
                .put("id", "metrics-report")
                .put("transport", "streamable-http")
                .put("url", "https://user:pass@mcp.example.internal/metrics-report");
        dirty.set("auth", json.createObjectNode().put("mode", "none"));
        dirty.set("toolAllowlist", json.createArrayNode());
        ArrayNode projected = validator.projectSafe(json.createArrayNode().add(dirty));
        assertThat(projected.get(0).path("url").asText())
                .isEqualTo("https://mcp.example.internal/metrics-report")
                .doesNotContain("user:pass");
    }

    @Test
    void rejectsSensitiveNonSecretHeaderNames() throws Exception {
        ArrayNode slots = json.createArrayNode().add(slot("metrics-report", false));
        for (String headerName : new String[]{"Cookie", "X-ApiKey", "apikey", "X-Access-Key", "Authorization"}) {
            ObjectNode server = server("metrics-report", json.createArrayNode().add("metrics.get_summary"));
            ObjectNode auth = (ObjectNode) server.get("auth");
            auth.set("headers", json.createObjectNode().put(headerName, "should-not-persist"));
            assertThatThrownBy(() -> validator.validateAndNormalize(json.createArrayNode().add(server), slots))
                    .as("header %s", headerName)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("sensitive header");
        }
    }

    @Test
    void acceptsHttpUrlWithHostForMvpInternalTest() throws Exception {
        ArrayNode slots = json.createArrayNode().add(slot("metrics-report", false));
        ObjectNode server = server("metrics-report", json.createArrayNode().add("metrics.get_summary"));
        server.put("url", "http://mcp.example.internal:30088/gateway/report/mcp");
        ArrayNode normalized = validator.validateAndNormalize(json.createArrayNode().add(server), slots);
        assertThat(normalized.get(0).path("url").asText())
                .isEqualTo("http://mcp.example.internal:30088/gateway/report/mcp");
    }

    @Test
    void rejectsImdsAndLinkLocalUrls() throws Exception {
        ArrayNode slots = json.createArrayNode().add(slot("metrics-report", false));
        for (String denied : new String[]{
                "http://169.254.169.254/latest/meta-data/",
                "https://169.254.1.1/mcp",
                "http://[fe80::1]/80/mcp",
                "http://[::ffff:169.254.169.254]/80/mcp",
                "http://[::ffff:a9fe:a9fe]/80/mcp"
        }) {
            ObjectNode server = server("metrics-report", json.createArrayNode().add("metrics.get_summary"));
            server.put("url", denied);
            assertThatThrownBy(() -> validator.validateAndNormalize(json.createArrayNode().add(server), slots))
                    .as("url %s", denied)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("link-local");
        }
    }

    @Test
    void rejectsNonHttpSchemes() throws Exception {
        ArrayNode slots = json.createArrayNode().add(slot("metrics-report", false));
        ObjectNode server = server("metrics-report", json.createArrayNode().add("metrics.get_summary"));
        server.put("url", "ftp://mcp.example.internal/metrics-report");
        assertThatThrownBy(() -> validator.validateAndNormalize(json.createArrayNode().add(server), slots))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("http or https");
    }

    @Test
    void requiresSlotsBeforePersistingServers() throws Exception {
        ObjectNode server = server("metrics-report", json.createArrayNode().add("metrics.get_summary"));
        assertThatThrownBy(() -> validator.validateAndNormalize(json.createArrayNode().add(server), json.createArrayNode()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("remoteMcpSlots");
    }

    private ObjectNode slot(String id, boolean required) {
        return json.createObjectNode().put("id", id).put("transport", "streamable-http").put("required", required);
    }

    private ObjectNode server(String id, ArrayNode allowlist) {
        ObjectNode auth = json.createObjectNode()
                .put("secretRef", "weaver/mcp/metrics-report-token")
                .set("headers", json.createObjectNode().put("X-Client-Id", "metrics-work-efficiency"));
        ObjectNode server = json.createObjectNode()
                .put("id", id)
                .put("transport", "streamable-http")
                .put("url", "https://mcp.example.internal/metrics-report");
        server.set("auth", auth);
        server.set("toolAllowlist", allowlist);
        return server;
    }
}
