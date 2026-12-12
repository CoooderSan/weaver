package io.ecochain.weaver.mcp.controller;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

/**
 * 只在 MCP 端点上捕获转发头，覆盖这一次请求的生命周期
 */
public class ToolHeaderFilter extends OncePerRequestFilter {

    private final List<String> headerNames;
    private final McpRequestPaths mcpPaths;

    /**
     * @param headerNames 允许转发的头名；不可空
     * @param mcpPaths MCP 传输路径匹配；不可空
     */
    public ToolHeaderFilter(List<String> headerNames, McpRequestPaths mcpPaths) {
        this.headerNames = headerNames;
        this.mcpPaths = mcpPaths;
    }

    /**
     * 回环打到 Controller 的请求不在 MCP 路径上，不能覆盖掉正在使用的头
     *
     * @param request 当前请求；不可空
     * @return true 表示不捕获
     */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !mcpPaths.matches(request);
    }

    /**
     * @param request 当前 MCP 请求；不可空
     * @param response 当前响应；本过滤器不写响应
     * @param chain 剩余过滤器链；不可空
     * @throws ServletException 下游失败时
     * @throws IOException 下游失败时
     */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        ToolHeaders.capture(request, headerNames);
        try {
            chain.doFilter(request, response);
        } finally {
            ToolHeaders.clear();
        }
    }
}
