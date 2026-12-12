package io.ecochain.weaver.examples.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tomcat 只有一条工作线程时，MCP 回环仍要在超时前返回报价
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.tomcat.threads.max=1",
        "server.tomcat.threads.min-spare=1",
        "mcp.controller.loopback-concurrency=2"
})
class LoopbackPoolSaturationTest {

    private static final String BEARER = "Bearer " + CatalogActorFilter.ALLOWED_ACTOR;

    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    @LocalServerPort
    private int port;

    /**
     * 入口线程若一直占着唯一的 Tomcat 线程，回环无法被接受，这个调用会超时
     *
     * @throws Exception 传输失败时
     */
    @Test
    void quoteReturnsWhenTheServletPoolHasOnlyOneThread() throws Exception {
        String sessionId = openSession();
        HttpResponse<String> response = post(sessionId,
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"get_quote\",\"arguments\":{\"sku\":\"widget\"}}}");
        assertThat(response.statusCode()).isBetween(200, 299);
        String text = toolText(json.readTree(jsonBody(response.body())));
        assertThat(text).contains("Demo widget").contains("1250");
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
                .timeout(Duration.ofSeconds(8))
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
     * @return 可见文本
     */
    private static String toolText(JsonNode message) {
        StringBuilder text = new StringBuilder();
        for (JsonNode item : message.path("result").path("content")) {
            text.append(item.path("text").asText());
        }
        return text.toString();
    }
}
