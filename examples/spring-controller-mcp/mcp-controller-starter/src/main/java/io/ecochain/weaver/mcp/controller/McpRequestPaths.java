package io.ecochain.weaver.mcp.controller;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.server.PathContainer;
import org.springframework.http.server.RequestPath;
import org.springframework.web.util.ServletRequestPathUtils;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

/**
 * 与 Spring AI WebMvc STREAMABLE 相同的精确 MCP 路径
 * <p>
 * {@code mcp-endpoint} 原值会直接交给 {@code RouterFunctions.GET/POST/DELETE}。
 * 过滤器和 Servlet 映射必须用同一条精确路径，不能删尾斜杠，也不能把通配模式静默改写成另一条覆盖
 */
public final class McpRequestPaths {

    private final String mcpPath;
    private final PathPattern exact;

    /**
     * @param mcpPath 配置的精确应用内路径，例如 {@code /mcp} 或 {@code /mcp/}；不可空
     */
    public McpRequestPaths(String mcpPath) {
        this.mcpPath = requireExactEndpoint(mcpPath);
        this.exact = new PathPatternParser().parse(this.mcpPath);
    }

    /**
     * @return 配置原值，含尾斜杠（如果写了）
     */
    public String mcpPath() {
        return mcpPath;
    }

    /**
     * 是否命中 MCP 传输端点。按 DispatcherServlet 的应用内路径匹配，含 context-path
     *
     * @param request 当前请求；可空
     * @return true 表示应做 MCP 入口检查
     */
    public boolean matches(HttpServletRequest request) {
        if (request == null) {
            return false;
        }
        PathContainer withinApp = requestPath(request).pathWithinApplication();
        return exact.matches(withinApp);
    }

    /**
     * Servlet 精确映射。{@code /mcp/} 按规范是精确路径，不是 {@code /mcp/*} 前缀
     *
     * @param mcpPath 已校验的精确路径
     * @return 只含这一条 url-pattern
     */
    public static String[] urlPatterns(String mcpPath) {
        return new String[] { requireExactEndpoint(mcpPath) };
    }

    /**
     * 缺省与 Spring AI 一样是 {@code /mcp}。显式值必须原样可用：以 {@code /} 开头的精确路径，
     * 允许尾斜杠，拒绝通配、路径变量和空段。不静默补斜杠或删斜杠
     *
     * @param configured 配置原值；null 表示未写，按 {@code /mcp}
     * @return 与 RouterFunction 相同的精确路径
     */
    public static String requireExactEndpoint(String configured) {
        if (configured != null && configured.isBlank()) {
            throw new IllegalStateException(
                    "spring.ai.mcp.server.streamable-http.mcp-endpoint must not be blank");
        }
        String path = configured == null ? "/mcp" : configured;
        if (!path.startsWith("/")) {
            throw new IllegalStateException(
                    "spring.ai.mcp.server.streamable-http.mcp-endpoint must be an exact path starting with /");
        }
        if (path.contains("*") || path.contains("{") || path.contains("}") || path.contains("?")
                || path.contains(";") || path.contains("#") || path.contains(" ")) {
            throw new IllegalStateException(
                    "spring.ai.mcp.server.streamable-http.mcp-endpoint must be an exact path, not a pattern");
        }
        if (path.contains("//")) {
            throw new IllegalStateException(
                    "spring.ai.mcp.server.streamable-http.mcp-endpoint must not contain empty segments");
        }
        try {
            new PathPatternParser().parse(path);
        } catch (RuntimeException failure) {
            throw new IllegalStateException(
                    "spring.ai.mcp.server.streamable-http.mcp-endpoint is not a valid exact MVC path", failure);
        }
        return path;
    }

    /**
     * 优先用 DispatcherServlet 已经解析的 RequestPath
     *
     * @param request 当前请求；不可空
     * @return 含 context-path 的请求路径
     */
    static RequestPath requestPath(HttpServletRequest request) {
        if (ServletRequestPathUtils.hasParsedRequestPath(request)) {
            return ServletRequestPathUtils.getParsedRequestPath(request);
        }
        return RequestPath.parse(request.getRequestURI(), request.getContextPath());
    }
}
