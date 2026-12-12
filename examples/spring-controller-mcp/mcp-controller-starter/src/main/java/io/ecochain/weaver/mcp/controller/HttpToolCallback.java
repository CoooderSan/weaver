package io.ecochain.weaver.mcp.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.web.util.UriUtils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * 一个 MCP 工具对应一个 Controller 接口
 * <p>
 * 调用走 127.0.0.1 附加 connector 上的真实 HTTP，而不是直接调 bean，这样容器、过滤器、参数绑定、校验和鉴权与普通请求一致
 */
public class HttpToolCallback implements ToolCallback {

    private static final ExecutorService BODY_READS = Executors.newVirtualThreadPerTaskExecutor();

    private final ToolSpec spec;
    private final Supplier<String> baseUrl;
    private final ControllerHandlerGate gate;
    private final int maxResponseBytes;
    private final Duration responseTimeout;
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    /**
     * @param spec 工具规格；不可空
     * @param baseUrl 回环根地址，含附加 connector 端口和 context-path；每次调用时解析
     * @param gate 回环执行前门闩；每次调用签发短命票据
     * @param maxResponseBytes 响应正文上限，字节；小于 1 时按 1MiB
     * @param timeoutMs 从发出请求到读完正文的时限，毫秒；小于 1 时按 30s
     */
    public HttpToolCallback(ToolSpec spec, Supplier<String> baseUrl, ControllerHandlerGate gate, int maxResponseBytes,
                            int timeoutMs) {
        this.spec = spec;
        this.baseUrl = baseUrl;
        this.gate = gate;
        this.maxResponseBytes = maxResponseBytes < 1 ? 1_048_576 : maxResponseBytes;
        this.responseTimeout = Duration.ofMillis(timeoutMs < 1 ? 30_000 : timeoutMs);
    }

    /**
     * @return Spring AI 使用的工具定义
     */
    @Override
    public ToolDefinition getToolDefinition() {
        return ToolDefinition.builder()
                .name(spec.name())
                .description(spec.description())
                .inputSchema(spec.jsonSchema())
                .build();
    }

    /**
     * @param toolInput 工具入参 JSON；空白视为空对象
     * @return Controller 成功响应的正文
     */
    @Override
    public String call(String toolInput) {
        return call(toolInput, null);
    }

    /**
     * @param toolInput 工具入参 JSON；空白视为空对象，非对象直接拒绝
     * @param toolContext Spring AI 上下文；鉴权头不从这里读，而来自 MCP 请求
     * @return Controller 成功响应的正文
     */
    @Override
    public String call(String toolInput, ToolContext toolContext) {
        long deadlineNanos = System.nanoTime() + responseTimeout.toNanos();
        LoopbackCallTicket ticket = gate.admit(spec, deadlineNanos);
        try {
            JsonNode arguments = parseObjectInput(toolInput);
            CallParts parts = parts(arguments);
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(parts.url()))
                    .timeout(responseTimeout);
            if (parts.body() != null) {
                builder.header("Content-Type", "application/json");
                builder.method(spec.httpMethod(), HttpRequest.BodyPublishers.ofString(parts.body()));
            } else {
                builder.method(spec.httpMethod(), HttpRequest.BodyPublishers.noBody());
            }
            ToolHeaders.current().forEach(builder::header);
            builder.setHeader(ControllerHandlerGate.HEADER, ticket.id());
            CompletableFuture<HttpResponse<InputStream>> exchange =
                    http.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
            HttpResponse<InputStream> response;
            try {
                // orTimeout 只让 future 完成，不会取消 HttpClient 交换；超时或中断必须先作废未开始票据再 cancel
                response = exchange.get(remainingMillis(deadlineNanos), TimeUnit.MILLISECONDS);
            } catch (TimeoutException timeout) {
                boolean notStarted = ticket.timedOutBeforeStart();
                exchange.cancel(true);
                throw timeoutBeforeOrUnknown(notStarted);
            } catch (InterruptedException interrupted) {
                boolean notStarted = ticket.timedOutBeforeStart();
                exchange.cancel(true);
                Thread.currentThread().interrupt();
                throw timeoutBeforeOrUnknown(notStarted);
            } catch (ExecutionException execution) {
                Throwable cause = execution.getCause() == null ? execution : execution.getCause();
                if (isTimeout(cause)) {
                    boolean notStarted = ticket.timedOutBeforeStart();
                    exchange.cancel(true);
                    throw timeoutBeforeOrUnknown(notStarted);
                }
                exchange.cancel(true);
                throw sanitizeFailure(cause, ticket);
            }
            int status = response.statusCode();
            try (InputStream body = response.body()) {
                if (status < 200 || status >= 300) {
                    throw new IllegalStateException("controller returned " + status);
                }
                return readBounded(body, maxResponseBytes, deadlineNanos);
            }
        } catch (RuntimeException failure) {
            throw sanitizeFailure(failure, ticket);
        } catch (Exception failure) {
            throw sanitizeFailure(failure, ticket);
        } finally {
            // 头和票据只覆盖这一次调用，结束必须清掉，不能留给后续请求
            gate.release(ticket.id());
        }
    }

    /**
     * 空白当空对象。数组、标量、null 与 JSON Schema 的 object 入参不一致，直接拒绝
     *
     * @param toolInput 工具入参 JSON；可空
     * @return 对象节点
     */
    private JsonNode parseObjectInput(String toolInput) {
        try {
            JsonNode arguments = toolInput == null || toolInput.isBlank()
                    ? json.createObjectNode()
                    : json.readTree(toolInput);
            if (arguments == null || !arguments.isObject()) {
                throw new IllegalStateException("tool input must be a JSON object");
            }
            return arguments;
        } catch (RuntimeException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalStateException("tool input must be a JSON object", failure);
        }
    }

    /**
     * 路径变量填进模板，查询数组按 JSON Schema 逐项放到查询串，空数组仍发出参数名。失败信息不含内部 URL
     *
     * @param arguments 工具入参对象；不可空
     * @return 回环 URL 与可选 JSON 体
     */
    private CallParts parts(JsonNode arguments) {
        String path = spec.path();
        List<QueryPair> query = new ArrayList<>();
        String body = null;
        for (ToolSpec.ToolParameter parameter : spec.parameters()) {
            JsonNode value = arguments.get(parameter.name());
            boolean missing = value == null || value.isNull() || value.isMissingNode();
            if (missing) {
                if (parameter.required()) {
                    throw new IllegalStateException(parameter.location() + " parameter is required");
                }
                continue;
            }
            if ("body".equals(parameter.location())) {
                body = jsonBody(parameter, value);
                continue;
            }
            if ("path".equals(parameter.location())) {
                String placeholder = "{" + parameter.name() + "}";
                if (!path.contains(placeholder)) {
                    throw new IllegalStateException("path parameter is not in the route template");
                }
                path = path.replace(placeholder, encodePathSegment(scalarText(value, parameter.type())));
                continue;
            }
            bindQuery(parameter, value, query);
        }
        if (path.indexOf('{') >= 0) {
            throw new IllegalStateException("path parameter is required");
        }
        StringBuilder target = new StringBuilder(baseUrl.get()).append(path);
        if (!query.isEmpty()) {
            target.append('?');
            for (int i = 0; i < query.size(); i++) {
                if (i > 0) {
                    target.append('&');
                }
                QueryPair pair = query.get(i);
                target.append(encodeQueryParam(pair.name())).append('=').append(encodeQueryParam(pair.value()));
            }
        }
        return new CallParts(target.toString(), body);
    }

    /**
     * 数组参数必须是 JSON 数组。空数组发出 {@code name=}，不省略成“没这个条件”。标量不自动升格
     *
     * @param parameter 查询参数规格
     * @param value 工具入参节点
     * @param query 已累积的查询对
     */
    private static void bindQuery(ToolSpec.ToolParameter parameter, JsonNode value, List<QueryPair> query) {
        if ("array".equals(parameter.type())) {
            if (!value.isArray()) {
                throw new IllegalStateException("query parameter has invalid type");
            }
            String itemType = parameter.itemsType() == null ? "string" : parameter.itemsType();
            if (value.isEmpty()) {
                query.add(new QueryPair(parameter.name(), ""));
                return;
            }
            for (JsonNode item : value) {
                query.add(new QueryPair(parameter.name(), scalarText(item, itemType)));
            }
            return;
        }
        if (value.isArray() || value.isObject()) {
            throw new IllegalStateException("query parameter has invalid type");
        }
        query.add(new QueryPair(parameter.name(), scalarText(value, parameter.type())));
    }

    /**
     * @param parameter body 规格
     * @param value 工具入参节点
     * @return JSON 正文
     */
    private String jsonBody(ToolSpec.ToolParameter parameter, JsonNode value) {
        try {
            if ("string".equals(parameter.type())) {
                if (!value.isTextual()) {
                    throw new IllegalStateException("request body has invalid type");
                }
                return json.writeValueAsString(value.asText());
            }
            if (value.isMissingNode() || value.isNull()) {
                throw new IllegalStateException("request body is required");
            }
            return json.writeValueAsString(value);
        } catch (RuntimeException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalStateException("request body could not be encoded", failure);
        }
    }

    /**
     * JSON 类型必须对上，不能把错误项丢掉或改写成字符串
     *
     * @param value JSON 节点
     * @param jsonType 期望的 JSON Schema 类型
     * @return 写入查询或路径的文本
     */
    static String scalarText(JsonNode value, String jsonType) {
        if (value == null || value.isNull() || value.isMissingNode() || value.isArray() || value.isObject()) {
            throw new IllegalStateException("query parameter has invalid type");
        }
        if ("integer".equals(jsonType)) {
            if (!value.isIntegralNumber()) {
                throw new IllegalStateException("query parameter has invalid type");
            }
            return value.asText();
        }
        if ("number".equals(jsonType)) {
            if (!value.isNumber()) {
                throw new IllegalStateException("query parameter has invalid type");
            }
            return value.asText();
        }
        if ("boolean".equals(jsonType)) {
            if (!value.isBoolean()) {
                throw new IllegalStateException("query parameter has invalid type");
            }
            return value.asText();
        }
        if (!value.isTextual()) {
            throw new IllegalStateException("query parameter has invalid type");
        }
        return value.asText();
    }

    /**
     * 有界且有时限。不使用 {@code maxBytes + 1} 当数组长度。超时或超限会关闭流以取消剩余读取
     *
     * @param body 响应流；不可空
     * @param maxBytes 最大字节数，必须大于 0
     * @param deadlineNanos 截止时间，{@link System#nanoTime()}
     * @return UTF-8 正文
     */
    static String readBounded(InputStream body, int maxBytes, long deadlineNanos) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 8192));
        byte[] buf = new byte[8192];
        int total = 0;
        while (true) {
            long remaining = deadlineNanos - System.nanoTime();
            if (remaining <= 0) {
                closeQuietly(body);
                throw new IllegalStateException("controller execution result is unknown; do not retry blindly");
            }
            int space = maxBytes - total;
            int want = space > 0 ? Math.min(buf.length, space) : 1;
            Future<Integer> read = BODY_READS.submit(() -> body.read(buf, 0, want));
            int n;
            try {
                n = read.get(remaining, TimeUnit.NANOSECONDS);
            } catch (TimeoutException timeout) {
                read.cancel(true);
                closeQuietly(body);
                throw new IllegalStateException("controller execution result is unknown; do not retry blindly");
            } catch (InterruptedException interrupted) {
                read.cancel(true);
                closeQuietly(body);
                Thread.currentThread().interrupt();
                throw new IllegalStateException("controller execution result is unknown; do not retry blindly");
            } catch (ExecutionException execution) {
                closeQuietly(body);
                Throwable cause = execution.getCause();
                if (cause instanceof IOException io) {
                    throw io;
                }
                throw new IllegalStateException("controller call failed", execution);
            }
            if (n < 0) {
                break;
            }
            if (space <= 0 || total > maxBytes - n) {
                closeQuietly(body);
                throw new IllegalStateException("controller response exceeded " + maxBytes + " bytes");
            }
            out.write(buf, 0, n);
            total += n;
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    /**
     * @param body 响应流；可空
     */
    private static void closeQuietly(InputStream body) {
        if (body == null) {
            return;
        }
        try {
            body.close();
        } catch (IOException ignored) {
            // 已经决定失败，关闭失败不再覆盖原因
        }
    }

    /**
     * @param deadlineNanos 截止时间
     * @return 剩余毫秒，至少 1
     */
    private static long remainingMillis(long deadlineNanos) {
        long remaining = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
        return remaining < 1 ? 1 : remaining;
    }

    /**
     * 尚未开始则可确定没有这次调用的副作用；已经开始不能回滚，不得建议盲重试。
     * 调用方必须先 {@link LoopbackCallTicket#timedOutBeforeStart()}，再取消 HTTP 交换。
     * 已经 EXPIRED 仍归入未开始，不能把 expireIfPending=false 笼统当成未知
     *
     * @param notStarted true 表示票据从未进入 STARTED
     * @return 超时失败
     */
    private static IllegalStateException timeoutBeforeOrUnknown(boolean notStarted) {
        if (notStarted) {
            return new IllegalStateException("controller call timed out before execution");
        }
        return new IllegalStateException("controller execution result is unknown; do not retry blindly");
    }

    /**
     * @param failure 原始失败；可空
     * @return true 表示等待响应头阶段超时
     */
    private static boolean isTimeout(Throwable failure) {
        Throwable current = failure;
        while (current != null) {
            if (current instanceof TimeoutException || current instanceof HttpTimeoutException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    /**
     * 超时与无法证明未执行的传输失败都提示结果未知、不得盲重试。已开始的调用不能回滚。
     * 已知的入参/状态说明仍原样保留
     *
     * @param failure 原始失败
     * @param ticket 本次回环票据；可空，空则无法证明未执行
     * @return 可对外抛出的异常
     */
    private static IllegalStateException sanitizeFailure(Throwable failure, LoopbackCallTicket ticket) {
        if (failure instanceof IllegalStateException illegal && illegal.getMessage() != null
                && (illegal.getMessage().startsWith("controller ") || illegal.getMessage().startsWith("tool ")
                || illegal.getMessage().startsWith("query ") || illegal.getMessage().startsWith("request ")
                || illegal.getMessage().startsWith("path ") || illegal.getMessage().startsWith("body "))) {
            return illegal;
        }
        boolean started = ticket != null && ticket.started();
        if (isTimeout(failure) || isIndeterminateTransport(failure) || started) {
            return new IllegalStateException("controller execution result is unknown; do not retry blindly");
        }
        return new IllegalStateException("controller call failed");
    }

    /**
     * 连接中断、重置等传输失败无法证明 Controller 没跑过
     *
     * @param failure 原始失败；可空
     * @return true 表示应按未知结果处理
     */
    private static boolean isIndeterminateTransport(Throwable failure) {
        Throwable current = failure;
        while (current != null) {
            if (current instanceof IOException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    /**
     * @param value 路径段；不可空
     * @return 按 URI 路径段编码的文本，空格为 {@code %20} 而不是 {@code +}
     */
    private static String encodePathSegment(String value) {
        return UriUtils.encodePathSegment(value, StandardCharsets.UTF_8);
    }

    /**
     * {@code UriUtils.encodeQueryParam} 会留下字面 {@code +}，Tomcat 查询解码会把它变成空格。
     * 先按 application/x-www-form-urlencoded 编码（字面 + 变成 %2B），再把空格的 + 换成 %20
     *
     * @param value 查询键或值；不可空
     * @return 查询安全编码，{@code C++} 到达 Controller 仍是 {@code C++}
     */
    private static String encodeQueryParam(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /**
     * @param url 回环目标；不含到错误消息里
     * @param body JSON 正文；无 body 时为 null
     */
    private record CallParts(String url, String body) {
    }

    /**
     * @param name 查询参数名
     * @param value 已经过类型校验的单个值；空数组时为空串
     */
    private record QueryPair(String name, String value) {
    }
}
