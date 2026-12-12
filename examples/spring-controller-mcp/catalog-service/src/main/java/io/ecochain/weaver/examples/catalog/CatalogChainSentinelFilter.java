package io.ecochain.weaver.examples.catalog;

import io.ecochain.weaver.mcp.controller.McpRequestPaths;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 本地演示用的合成入口过滤器：验证 MCP 路径上容器原链仍会调度这些过滤器
 * <p>
 * 不读取、不记录任何凭据。拒绝只看约定的 sentinel 头值，通过时写入阶段名，
 * 用来证明普通 Filter Bean 与同序 RegistrationBean 仍由容器调度，而不是 Starter 重放
 */
public final class CatalogChainSentinelFilter extends OncePerRequestFilter {

    static final String SENTINEL_HEADER = "X-Catalog-Chain-Sentinel";
    static final String STAGE_HEADER = "X-Catalog-Chain-Sentinel-Stage";

    private final McpRequestPaths mcpPaths;
    private final String rejectValue;
    private final String stageName;

    /**
     * @param mcpPaths 与 RouterFunction 相同的精确 MCP 路径；不可空
     * @param rejectValue 请求头等于该值时直接 403；不可空
     * @param stageName 通过时写入的阶段名，如 {@code before} / {@code after}；不可空
     */
    public CatalogChainSentinelFilter(McpRequestPaths mcpPaths, String rejectValue, String stageName) {
        this.mcpPaths = mcpPaths;
        this.rejectValue = rejectValue;
        this.stageName = stageName;
    }

    /**
     * 非 MCP 路径原样放行。MCP 路径上先看拒绝 sentinel，再标记本阶段并继续链
     *
     * @param request 当前请求；不可空
     * @param response 当前响应；拒绝时写入 403
     * @param filterChain 后续过滤器；通过时才会调用
     * @throws ServletException 下游失败时
     * @throws IOException 下游失败或写状态失败时
     */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        if (!mcpPaths.matches(request)) {
            filterChain.doFilter(request, response);
            return;
        }
        String sentinel = request.getHeader(SENTINEL_HEADER);
        if (rejectValue.equals(sentinel)) {
            // 合成拒绝点：只表示过滤器链命中，不携带身份或密钥
            response.sendError(HttpServletResponse.SC_FORBIDDEN, "catalog-chain-sentinel");
            return;
        }
        // 同名阶段头可出现多次：plain / before / after 都必须由容器原链调度才会出现
        response.addHeader(STAGE_HEADER, stageName);
        filterChain.doFilter(request, response);
    }
}
