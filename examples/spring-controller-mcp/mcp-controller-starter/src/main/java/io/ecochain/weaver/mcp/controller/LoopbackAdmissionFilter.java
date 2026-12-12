package io.ecochain.weaver.mcp.controller;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * MCP 入口过载时立即 503；通过时原样继续容器 FilterChain
 * <p>
 * 本过滤器只做名额判断和 GET SSE 响应头刷新，不 startAsync、不重放、不调用 DispatcherServlet。
 * 通过后原样 {@code chain.doFilter}，鉴权/审计/普通 Filter Bean 仍由容器调度
 */
public class LoopbackAdmissionFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(LoopbackAdmissionFilter.class);

    private final McpRequestPaths mcpPaths;
    private final LoopbackBudget budget;

    /**
     * @param mcpPaths MCP 传输路径匹配；不可空
     * @param budget 同时进入 MCP 入口的名额；不可空
     */
    public LoopbackAdmissionFilter(McpRequestPaths mcpPaths, LoopbackBudget budget) {
        this.mcpPaths = mcpPaths;
        this.budget = budget;
    }

    /**
     * 只限制 MCP 入口。回环打到 Controller 的请求走附加 connector，不占用这份名额
     *
     * @param request 当前请求；不可空
     * @return true 表示不检查名额
     */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !mcpPaths.matches(request);
    }

    /**
     * 名额用尽时写 503 并返回，不进入后续链；成功则原样继续容器链，确认是 GET SSE 时补一次 flush，结束时归还名额
     *
     * @param request 当前 MCP 请求；不可空
     * @param response 当前响应；过载时写入 503
     * @param chain 容器剩余过滤器链；通过时必须调用
     */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!budget.tryAcquire()) {
            log.warn("mcp entry overloaded, rejecting request");
            writeServiceUnavailable(response);
            return;
        }
        try {
            chain.doFilter(request, response);
            flushOpenAsyncGetSse(request, response);
        } finally {
            budget.release();
        }
    }

    /**
     * 仅对已确认的 GET SSE 刷新响应头
     * <p>
     * POST 工具调用也会 startAsync，提前 flush 会在异步状态或安全头写完之前提交。
     * 不自己 startAsync，也不改 FilterChain
     *
     * @param request 当前 MCP 请求；不可空
     * @param response 当前响应；不可空
     */
    private static void flushOpenAsyncGetSse(HttpServletRequest request, HttpServletResponse response) {
        if (!"GET".equalsIgnoreCase(request.getMethod()) || !request.isAsyncStarted() || response.isCommitted()) {
            return;
        }
        String contentType = response.getContentType();
        String accept = request.getHeader("Accept");
        boolean sse = (contentType != null && contentType.contains("text/event-stream"))
                || (accept != null && accept.contains("text/event-stream"));
        if (!sse) {
            return;
        }
        try {
            response.flushBuffer();
        } catch (IOException ignored) {
            // 客户端已断开时忽略；流本身由 Spring SSE 收尾
        }
    }

    /**
     * @param response 过载时写入 503；不可空
     */
    private static void writeServiceUnavailable(HttpServletResponse response) {
        if (response.isCommitted()) {
            return;
        }
        try {
            response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE, "mcp loopback overloaded");
        } catch (IOException ignored) {
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        }
    }
}
