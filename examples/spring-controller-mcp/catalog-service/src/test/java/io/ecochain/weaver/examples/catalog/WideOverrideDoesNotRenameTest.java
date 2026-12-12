package io.ecochain.weaver.examples.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.examples.fixtures.ExtraQuoteController;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * override 路径必须和模板全文相等。Ant 模式 /api/** 不能把另一条路由改名
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "mcp.controller.overrides[0].path=/api/quotes/{sku}",
        "mcp.controller.overrides[0].name=get_quote",
        "mcp.controller.overrides[0].method=GET",
        "mcp.controller.overrides[1].path=/api/**",
        "mcp.controller.overrides[1].name=stolen",
        "mcp.controller.overrides[1].method=GET"
})
@Import(ExtraQuoteController.class)
class WideOverrideDoesNotRenameTest {

    private static final String BEARER = "Bearer " + CatalogActorFilter.ALLOWED_ACTOR;

    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @LocalServerPort
    private int port;

    /**
     * @throws Exception MCP 传输失败时
     */
    @Test
    void listsDistinctNames() throws Exception {
        String sessionId = openSession();
        JsonNode listed = rpc(sessionId, "tools/list", "{}");
        List<String> names = new ArrayList<>();
        for (JsonNode tool : listed.path("result").path("tools")) {
            names.add(tool.path("name").asText());
        }
        assertThat(names).contains("get_quote", "ExtraQuote_extra");
        assertThat(names).doesNotContain("stolen");
    }

    /**
     * @return 随机端口上的根地址
     */
    private String base() {
        return "http://127.0.0.1:" + port;
    }

    /**
     * @return mcp-session-id
     * @throws Exception 握手失败时
     */
    private String openSession() throws Exception {
        HttpResponse<String> initialized = post(null, """
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"weaver-pi-durable-host","version":"0.0.0"}}}
                """);
        assertThat(initialized.statusCode()).isBetween(200, 299);
        String sessionId = initialized.headers().firstValue("mcp-session-id").orElse(null);
        assertThat(sessionId).isNotBlank();
        HttpResponse<String> ready = post(sessionId, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
        assertThat(ready.statusCode()).isBetween(200, 299);
        return sessionId;
    }

    /**
     * @param sessionId MCP 会话；initialize 之前为 null
     * @param body JSON-RPC 正文
     * @return HTTP 响应
     * @throws Exception 传输失败时
     */
    private HttpResponse<String> post(String sessionId, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base() + "/mcp"))
                .timeout(Duration.ofSeconds(10))
                .header("content-type", "application/json")
                .header("accept", "application/json, text/event-stream")
                .header("Authorization", BEARER)
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (sessionId != null) {
            request.header("mcp-session-id", sessionId);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    /**
     * @param sessionId MCP 会话
     * @param method JSON-RPC 方法
     * @param params 参数 JSON
     * @return 解析后的响应
     * @throws Exception 传输失败时
     */
    private JsonNode rpc(String sessionId, String method, String params) throws Exception {
        HttpResponse<String> response = post(sessionId,
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"" + method + "\",\"params\":" + params + "}");
        assertThat(response.statusCode()).isBetween(200, 299);
        return json.readTree(jsonBody(response.body()));
    }

    /**
     * @param body 响应正文；可空
     * @return JSON 文本
     */
    private static String jsonBody(String body) {
        String text = body == null ? "" : body.trim();
        for (String line : text.split("\n")) {
            if (line.startsWith("data:")) {
                return line.substring(5).trim();
            }
        }
        return text;
    }
}
