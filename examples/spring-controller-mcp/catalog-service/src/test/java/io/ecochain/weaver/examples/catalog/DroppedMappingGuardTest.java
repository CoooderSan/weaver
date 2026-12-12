package io.ecochain.weaver.examples.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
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
import io.ecochain.weaver.examples.fixtures.LiteralWidgetController;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 扫描时被丢掉的更具体映射，不能在路径变量填上之后被工具执行
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "mcp.controller.exclude[0]=/api/admin/**",
        "mcp.controller.exclude[1]=/api/quotes/widget"
})
@Import(LiteralWidgetController.class)
class DroppedMappingGuardTest {

    private static final String BEARER = "Bearer " + CatalogActorFilter.ALLOWED_ACTOR;

    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @LocalServerPort
    private int port;

    @Autowired
    private QuoteService quotes;

    /**
     * 字面路径比 /api/quotes/{sku} 更具体，但 exclude 把它从工具清单里拿掉了。
     * 用 sku=widget 调 get_quote 时，这个方法不能执行
     *
     * @throws Exception HTTP 或 MCP 传输失败时
     */
    @Test
    void droppedMoreSpecificHandlerDoesNotRunWhenTheToolPathWouldHitIt() throws Exception {
        LiteralWidgetController.hits.set(0);
        HttpResponse<String> direct = http.send(HttpRequest.newBuilder(URI.create(base() + "/api/quotes/widget"))
                .timeout(Duration.ofSeconds(5))
                .header("Authorization", BEARER)
                .GET()
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(direct.statusCode()).isEqualTo(200);
        assertThat(direct.body()).contains("dropped-handler");
        assertThat(LiteralWidgetController.hits).hasValue(1);

        McpSession session = openSession();
        JsonNode listed = rpc(session, "tools/list", "{}");
        List<String> names = new ArrayList<>();
        for (JsonNode tool : listed.path("result").path("tools")) {
            names.add(tool.path("name").asText());
        }
        assertThat(names).containsExactly("get_quote");

        LiteralWidgetController.hits.set(0);
        JsonNode called = rpc(session, "tools/call", "{\"name\":\"get_quote\",\"arguments\":{\"sku\":\"widget\"}}");
        String text = toolText(called);
        assertThat(LiteralWidgetController.hits).hasValue(0);
        assertThat(text).doesNotContain("dropped-handler").doesNotContain("Demo widget");
        assertThat(text).contains("409");

        int before = quotes.invocations();
        JsonNode other = rpc(session, "tools/call", "{\"name\":\"get_quote\",\"arguments\":{\"sku\":\"other\"}}");
        assertThat(LiteralWidgetController.hits).hasValue(0);
        assertThat(toolText(other)).contains("404");
        assertThat(quotes.invocations()).isGreaterThan(before);
    }

    /**
     * @return 示例在随机端口上的根地址
     */
    private String base() {
        return "http://127.0.0.1:" + port;
    }

    /**
     * @return 已完成 initialize 的会话
     * @throws Exception 传输失败或服务器拒绝握手时
     */
    private McpSession openSession() throws Exception {
        HttpResponse<String> initialized = post(null, """
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"weaver-pi-durable-host","version":"0.0.0"}}}
                """);
        assertThat(initialized.statusCode()).isBetween(200, 299);
        String sessionId = initialized.headers().firstValue("mcp-session-id").orElse(null);
        assertThat(sessionId).isNotBlank();
        HttpResponse<String> ready = post(sessionId, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
        assertThat(ready.statusCode()).isBetween(200, 299);
        return new McpSession(sessionId);
    }

    /**
     * @param session 已建立的 MCP 会话；不可空
     * @param method JSON-RPC 方法名；不可空
     * @param params 方法参数 JSON；不可空
     * @return 解析后的 JSON-RPC 响应
     * @throws Exception 传输或解析失败时
     */
    private JsonNode rpc(McpSession session, String method, String params) throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"" + method + "\",\"params\":" + params + "}";
        HttpResponse<String> response = post(session.sessionId(), body);
        assertThat(response.statusCode()).isBetween(200, 299);
        return json.readTree(jsonBody(response.body()));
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

    /**
     * @param message JSON-RPC 响应；不可空
     * @return 合并后的可见文本
     */
    private static String toolText(JsonNode message) {
        StringBuilder text = new StringBuilder();
        if (message.has("error")) {
            text.append(message.path("error").path("message").asText());
        }
        for (JsonNode item : message.path("result").path("content")) {
            text.append(item.path("text").asText());
        }
        if (message.path("result").path("isError").asBoolean(false)) {
            text.append(" isError");
        }
        return text.toString();
    }

    /**
     * @param sessionId 服务器返回的 mcp-session-id
     */
    private record McpSession(String sessionId) {
    }

}
