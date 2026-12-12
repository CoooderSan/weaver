package io.ecochain.weaver.mcp.controller;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestWrapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.connector.Connector;
import org.apache.catalina.connector.Request;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

/**
 * MCP 公共入口的 Origin / Host 校验
 * <p>
 * 覆盖实际进入 MCP 传输的请求（含 context-path 与尾斜杠），按规范校验有效 Origin：
 * 与本连接器可信入口同 origin 始终可用，再叠加精确配置的额外源。没有 Origin 头的非浏览器客户端仍可进入；
 * 已提供但为空、{@code null} 或无法解析的 Origin 视为无效。不读 {@code X-Forwarded-*} /
 * {@code Forwarded}。这是入口防护，不能宣称已根除上游 SDK 公告
 */
public class McpHttpEntranceFilter extends OncePerRequestFilter {

    private final McpRequestPaths mcpPaths;
    private final List<String> allowedHosts;
    private final List<String> allowedOrigins;

    /**
     * @param mcpPaths MCP 传输路径匹配；不可空
     * @param allowedHosts 允许的 Host 主机名；不可空
     * @param allowedOrigins 额外 Origin；空则只信同源，非空时同源仍然可用
     */
    public McpHttpEntranceFilter(McpRequestPaths mcpPaths, List<String> allowedHosts, List<String> allowedOrigins) {
        this.mcpPaths = mcpPaths;
        this.allowedHosts = List.copyOf(allowedHosts);
        this.allowedOrigins = List.copyOf(allowedOrigins);
    }

    /**
     * 不是 MCP 传输端点则跳过。回环打到 Controller 的请求不走这层 Origin 判断
     *
     * @param request 当前请求；不可空
     * @return true 表示不检查
     */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !mcpPaths.matches(request);
    }

    /**
     * 缺 Host、Host 不在白名单、或 Origin 无效 / 不同源时 403。不读取转发头，拒绝原因不含内部地址
     *
     * @param request 当前 MCP 请求；不可空
     * @param response 当前响应；拒绝时写入 403
     * @param chain 容器剩余过滤器链；通过时必须调用
     */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String hostHeader = request.getHeader("Host");
        if (hostHeader == null || hostHeader.isBlank()) {
            writeForbidden(response);
            return;
        }
        if (!allowedHost(hostName(hostHeader))) {
            writeForbidden(response);
            return;
        }
        String origin = request.getHeader("Origin");
        if (origin != null && !allowedOrigin(origin, hostHeader, request)) {
            writeForbidden(response);
            return;
        }
        chain.doFilter(request, response);
    }

    /**
     * 只解析 Host 头本身。转发头即使出现也不参与判断
     *
     * @param hostHeader {@code Host} 头原文；不可空
     * @return 小写主机名，不含端口
     */
    static String hostName(String hostHeader) {
        String value = hostHeader.trim();
        if (value.startsWith("[")) {
            int end = value.indexOf(']');
            return end > 0 ? value.substring(1, end).toLowerCase(Locale.ROOT) : value.toLowerCase(Locale.ROOT);
        }
        int colon = value.lastIndexOf(':');
        String name = colon > 0 ? value.substring(0, colon) : value;
        return name.toLowerCase(Locale.ROOT);
    }

    /**
     * @param hostName 已规范化的主机名
     * @return true 表示在允许列表中
     */
    private boolean allowedHost(String hostName) {
        return allowedHosts.contains(hostName);
    }

    /**
     * 已出现的 Origin 必须是可解析的 http/https 源。空白、{@code null} 字面量和缺 scheme/host 都拒绝。
     * 本连接器 scheme + Host 的同源始终可用；allowedOrigins 再叠加额外源。比较 scheme、主机和端口
     *
     * @param origin Origin 头；不可空
     * @param hostHeader Host 头；不可空
     * @param request 用来读真实连接器 scheme，不读转发头
     * @return true 表示可接受
     */
    private boolean allowedOrigin(String origin, String hostHeader, HttpServletRequest request) {
        String actual = canonicalizeOrigin(origin);
        if (actual == null) {
            return false;
        }
        String trusted = canonicalizeOrigin(connectorScheme(request) + "://" + hostHeader.trim());
        if (actual.equals(trusted)) {
            return true;
        }
        for (String allowed : allowedOrigins) {
            String expected = canonicalizeOrigin(allowed);
            if (actual.equals(expected)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 按 RFC 6454 收成 scheme://host[:port]。默认端口 80/443 省略。解析失败返回 null
     *
     * @param origin Origin 或 Host 拼出来的源；可空
     * @return 规范 Origin；无效时为 null
     */
    static String canonicalizeOrigin(String origin) {
        if (origin == null) {
            return null;
        }
        String trimmed = origin.trim();
        if (trimmed.isEmpty() || "null".equalsIgnoreCase(trimmed)) {
            return null;
        }
        URI parsed;
        try {
            parsed = URI.create(trimmed);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
        String scheme = parsed.getScheme() == null ? "" : parsed.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            return null;
        }
        String host = parsed.getHost();
        if (host == null || host.isBlank()) {
            return null;
        }
        host = host.toLowerCase(Locale.ROOT);
        int port = parsed.getPort();
        if (port == -1) {
            port = "https".equals(scheme) ? 443 : 80;
        }
        boolean defaultPort = ("http".equals(scheme) && port == 80) || ("https".equals(scheme) && port == 443);
        String hostPart = host.contains(":") ? "[" + host + "]" : host;
        return defaultPort ? scheme + "://" + hostPart : scheme + "://" + hostPart + ":" + port;
    }

    /**
     * 用容器 connector 的 scheme，不把 {@code X-Forwarded-Proto} 当权威。读不到时按明文 HTTP
     *
     * @param request 当前请求；不可空
     * @return {@code http} 或 {@code https}
     */
    static String connectorScheme(HttpServletRequest request) {
        ServletRequest current = request;
        while (current instanceof ServletRequestWrapper wrapper) {
            current = wrapper.getRequest();
        }
        if (current instanceof Request catalina) {
            Connector connector = catalina.getConnector();
            if (connector != null && connector.getScheme() != null && !connector.getScheme().isBlank()) {
                return connector.getScheme().toLowerCase(Locale.ROOT);
            }
        }
        return "http";
    }

    /**
     * @param response 当前响应；不可空
     */
    private static void writeForbidden(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType(MediaType.TEXT_PLAIN_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write("forbidden");
    }
}
