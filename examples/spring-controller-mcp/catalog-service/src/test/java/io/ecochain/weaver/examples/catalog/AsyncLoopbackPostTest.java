package io.ecochain.weaver.examples.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.examples.fixtures.AsyncQuoteController;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 仓库内异步 POST 回归：Callable / CompletableFuture 两阶段都过门禁，副作用一次；
 * 排队超时未执行，已开始超时未知且勿重试
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "mcp.controller.methods[0]=GET",
        "mcp.controller.methods[1]=POST",
        "mcp.controller.include[0]=/api/async/**",
        "mcp.controller.exclude[0]=/api/admin/**",
        "mcp.controller.loopback-timeout-ms=2000",
        "mcp.controller.loopback-threads=1",
        "mcp.controller.loopback-concurrency=4"
})
@Import(AsyncQuoteController.class)
class AsyncLoopbackPostTest {

    private static final String BEARER = "Bearer " + CatalogActorFilter.ALLOWED_ACTOR;

    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @LocalServerPort
    private int port;

    /**
     * 每个用例清零夹具计数
     */
    @BeforeEach
    void resetFixture() {
        AsyncQuoteController.reset();
    }

    /**
     * Callable 的 REQUEST 与异步阶段都执行，工具拿到成功结果，业务计数恰好一次
     *
     * @throws Exception MCP 传输失败时
     */
    @Test
    void callablePostRunsBothMvcPhasesOnce() throws Exception {
        String sessionId = openSession();
        JsonNode called = rpc(sessionId, "tools/call",
                "{\"name\":\"AsyncQuote_callable\",\"arguments\":{}}");
        String text = toolText(called);
        assertThat(text).withFailMessage("callable tool output: %s", called.toString()).doesNotContain("controller");
        JsonNode payload = json.readTree(text);
        assertThat(called.path("result").path("isError").asBoolean(false)).isFalse();
        assertThat(payload.path("kind").asText()).isEqualTo("callable");
        assertThat(payload.path("hits").asInt()).isEqualTo(1);
        assertThat(payload.path("phases").toString()).contains("request").contains("async");
        assertThat(AsyncQuoteController.callableHits()).isEqualTo(1);
    }

    /**
     * CompletableFuture 同样只进入一次业务，ASYNC 再派发不得 409
     *
     * @throws Exception MCP 传输失败时
     */
    @Test
    void completableFuturePostRunsBothMvcPhasesOnce() throws Exception {
        String sessionId = openSession();
        JsonNode called = rpc(sessionId, "tools/call",
                "{\"name\":\"AsyncQuote_future\",\"arguments\":{}}");
        String text = toolText(called);
        assertThat(text).withFailMessage("future tool output: %s", called.toString()).doesNotContain("controller");
        JsonNode payload = json.readTree(text);
        assertThat(called.path("result").path("isError").asBoolean(false)).isFalse();
        assertThat(payload.path("kind").asText()).isEqualTo("future");
        assertThat(payload.path("hits").asInt()).isEqualTo(1);
        assertThat(payload.path("phases").toString()).contains("request").contains("async");
        assertThat(AsyncQuoteController.futureHits()).isEqualTo(1);
    }

    /**
     * 单回环线程时，排队的 POST 必须在执行前超时；占着线程的调用已开始则结果未知、不得盲重试
     *
     * @throws Exception MCP 传输失败时
     */
    @Test
    void queuedPostTimesOutBeforeStartAndStartedTimeoutIsUnknown() throws Exception {
        String sessionId = openSession();
        CompletableFuture<JsonNode> slow = CompletableFuture.supplyAsync(() -> {
            try {
                return rpc(sessionId, "tools/call",
                        "{\"name\":\"AsyncQuote_slow\",\"arguments\":{}}");
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        });
        Thread.sleep(300);
        JsonNode queued = rpc(sessionId, "tools/call",
                "{\"name\":\"AsyncQuote_count\",\"arguments\":{}}");
        String queuedText = toolText(queued);
        assertThat(queuedText).contains("timed out before execution");
        assertThat(queuedText).doesNotContain("unknown");
        assertThat(queuedText).doesNotContain("do not retry");
        assertThat(AsyncQuoteController.countHits()).isZero();

        JsonNode slowDone = slow.join();
        String slowText = toolText(slowDone);
        assertThat(slowText).contains("unknown").contains("do not retry");
        assertThat(slowText).doesNotContain("before execution");
        assertThat(AsyncQuoteController.slowHits()).isEqualTo(1);

        Thread.sleep(4_000);
        JsonNode firstCount = rpc(sessionId, "tools/call",
                "{\"name\":\"AsyncQuote_count\",\"arguments\":{}}");
        assertThat(json.readTree(toolText(firstCount)).path("count").asInt()).isEqualTo(1);
        assertThat(AsyncQuoteController.countHits()).isEqualTo(1);
    }

    /**
     * @return 随机端口根地址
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
     * @param sessionId 已建立的会话
     * @param method JSON-RPC 方法
     * @param params 方法参数 JSON
     * @return 解析后的响应
     * @throws Exception 传输失败时
     */
    private JsonNode rpc(String sessionId, String method, String params) throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"" + method + "\",\"params\":" + params + "}";
        HttpResponse<String> response = post(sessionId, body);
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
                .timeout(Duration.ofSeconds(20))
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
}
