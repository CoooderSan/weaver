package io.ecochain.weaver.examples.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootVersion;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 白名单、只读方法和鉴权透传都对着真实 MCP 端点与回环 HTTP 断言
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CatalogMcpExposureTest {

    private static final String BEARER = "Bearer " + CatalogActorFilter.ALLOWED_ACTOR;

    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @LocalServerPort
    private int port;

    @Autowired
    private QuoteService quotes;

    /**
     * include 命中的 GET 才出现；POST 和 exclude 路径都不出现
     *
     * @throws Exception MCP 传输失败时
     */
    @Test
    void exposesOnlyTheAllowlistedGetTool() throws Exception {
        System.out.println("catalog-mcp spring-boot=" + SpringBootVersion.getVersion());
        McpSession session = openSession(BEARER);
        JsonNode listed = rpc(session, "tools/list", "{}");
        List<String> names = new ArrayList<>();
        for (JsonNode tool : listed.path("result").path("tools")) {
            names.add(tool.path("name").asText());
        }
        assertThat(names).containsExactly("get_quote");
        JsonNode tool = listed.path("result").path("tools").get(0);
        assertThat(tool.path("description").asText()).contains("sku");
        JsonNode sku = tool.path("inputSchema").path("properties").path("sku");
        assertThat(sku.path("type").asText()).isEqualTo("string");
        assertThat(tool.path("inputSchema").path("required").get(0).asText()).isEqualTo("sku");
        assertThat(listed.toString()).doesNotContain("audit").doesNotContain("import");
    }

    /**
     * 没有身份头时，回环请求被原鉴权链拒绝，业务方法不会执行
     *
     * @throws Exception HTTP 或 MCP 传输失败时
     */
    @Test
    void missingAuthorizationIsRejectedBeforeTheController() throws Exception {
        int before = quotes.invocations();
        HttpResponse<String> direct = http.send(HttpRequest.newBuilder(URI.create(base() + "/api/quotes/widget"))
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(direct.statusCode()).isEqualTo(401);
        assertThat(quotes.invocations()).isEqualTo(before);

        McpSession session = openSession(null);
        JsonNode called = rpc(session, "tools/call", "{\"name\":\"get_quote\",\"arguments\":{\"sku\":\"widget\"}}");
        assertThat(toolText(called)).contains("401");
        assertThat(quotes.invocations()).isEqualTo(before);
    }

    /**
     * Authorization 被转发到回环请求后，MCP 结果与直接调用 Controller 的正文一致
     *
     * @throws Exception HTTP 或 MCP 传输失败时
     */
    @Test
    void authorizationIsForwardedAndMatchesTheController() throws Exception {
        int before = quotes.invocations();
        HttpResponse<String> direct = http.send(HttpRequest.newBuilder(URI.create(base() + "/api/quotes/widget"))
                .timeout(Duration.ofSeconds(5))
                .header("Authorization", BEARER)
                .GET()
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(direct.statusCode()).isEqualTo(200);

        McpSession session = openSession(BEARER);
        JsonNode called = rpc(session, "tools/call", "{\"name\":\"get_quote\",\"arguments\":{\"sku\":\"widget\"}}");
        String text = toolText(called);
        assertThat(called.path("result").path("isError").asBoolean(false)).isFalse();
        assertThat(json.readTree(text)).isEqualTo(json.readTree(direct.body()));
        assertThat(text).contains("Demo widget").contains("1250");
        assertThat(quotes.invocations()).isGreaterThan(before);
    }

    /**
     * @return 示例在随机端口上的根地址
     */
    private String base() {
        return "http://127.0.0.1:" + port;
    }

    /**
     * 按 runtime host 的顺序建立会话，不额外发送 host 不会带的协议头
     *
     * @param authorization Authorization 头；null 表示不发送
     * @return 已完成 initialize 的会话
     * @throws Exception 传输失败或服务器拒绝握手时
     */
    private McpSession openSession(String authorization) throws Exception {
        HttpResponse<String> initialized = post("/mcp", authorization, null, """
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"weaver-pi-durable-host","version":"0.0.0"}}}
                """);
        assertThat(initialized.statusCode())
                .withFailMessage(() -> "initialize HTTP " + initialized.statusCode() + " " + initialized.body())
                .isBetween(200, 299);
        String sessionId = initialized.headers().firstValue("mcp-session-id").orElse(null);
        assertThat(sessionId).isNotBlank();
        HttpResponse<String> ready = post("/mcp", authorization, sessionId,
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
        assertThat(ready.statusCode()).isBetween(200, 299);
        return new McpSession(authorization, sessionId);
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
        HttpResponse<String> response = post("/mcp", session.authorization(), session.sessionId(), body);
        assertThat(response.statusCode())
                .withFailMessage(() -> method + " HTTP " + response.statusCode() + " " + response.body())
                .isBetween(200, 299);
        return json.readTree(jsonBody(response.body()));
    }

    /**
     * @param path 以 / 开头的路径
     * @param authorization Authorization 头；null 表示不发送
     * @param sessionId MCP 会话；initialize 之前为 null
     * @param body JSON-RPC 正文
     * @return HTTP 响应
     * @throws Exception 传输失败时
     */
    private HttpResponse<String> post(String path, String authorization, String sessionId, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base() + path))
                .timeout(Duration.ofSeconds(10))
                .header("content-type", "application/json")
                .header("accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        if (sessionId != null) {
            request.header("mcp-session-id", sessionId);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    /**
     * Spring AI 可能返回裸 JSON，也可能返回 SSE 的 data 行
     *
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
     * 工具错误可能在 JSON-RPC error 里，也可能在 result.isError 的文本里
     *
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
     * 一次 streamable 会话要复用的身份和会话号
     *
     * @param authorization Authorization 头；可为 null
     * @param sessionId 服务器返回的 mcp-session-id
     */
    private record McpSession(String authorization, String sessionId) {
    }
}
