package io.ecochain.weaver.mcp.controller;

import jakarta.servlet.http.HttpServletRequest;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 把 MCP 请求上允许转发的头带到回环调用
 * <p>
 * Controller 的鉴权只有看到和真人调用相同的身份才有意义，所以这些头跟着工具调用走，而不是丢掉
 */
public final class ToolHeaders {

    private static final ThreadLocal<Map<String, String>> CURRENT = new ThreadLocal<>();

    private ToolHeaders() {
    }

    /**
     * 记下当前 MCP 请求上的转发头，直到 {@link #clear()}
     *
     * @param request 入站 MCP 请求；不可空
     * @param headerNames 允许转发的头名；不可空
     */
    public static void capture(HttpServletRequest request, List<String> headerNames) {
        Map<String, String> headers = new LinkedHashMap<>();
        for (String name : headerNames) {
            if (name == null || name.isBlank()) {
                continue;
            }
            String value = request.getHeader(name);
            // 换行会把一个头拆成两个头，这种值不能进回环请求
            if (value == null || value.isBlank() || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) {
                continue;
            }
            headers.put(name, value);
        }
        CURRENT.set(Map.copyOf(headers));
    }

    /**
     * 池外线程继续派发时，把入口线程已经捕获的头装回去
     *
     * @param headers 已捕获的头；null 当作空
     */
    public static void install(Map<String, String> headers) {
        CURRENT.set(headers == null || headers.isEmpty() ? Map.of() : Map.copyOf(headers));
    }

    /**
     * @return 当前线程已捕获的头；过滤器之外为空
     */
    public static Map<String, String> current() {
        Map<String, String> headers = CURRENT.get();
        return headers == null ? Map.of() : headers;
    }

    /**
     * 清掉当前线程的头，避免泄漏到下一次请求
     */
    public static void clear() {
        CURRENT.remove();
    }
}
