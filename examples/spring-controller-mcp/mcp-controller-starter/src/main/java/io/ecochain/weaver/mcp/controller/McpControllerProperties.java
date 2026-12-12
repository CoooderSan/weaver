package io.ecochain.weaver.mcp.controller;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 哪些 Controller 可以暴露成 MCP 工具
 * <p>
 * include 默认为空，因此不写白名单就不会把整个服务的接口交给 Agent
 */
@ConfigurationProperties(prefix = "mcp.controller")
public record McpControllerProperties(
        boolean enabled,
        List<String> methods,
        List<String> include,
        List<String> exclude,
        List<String> forwardHeaders,
        List<McpControllerOverride> overrides,
        Integer loopbackConcurrency,
        Integer loopbackThreads,
        List<String> allowedHosts,
        List<String> allowedOrigins,
        Integer maxResponseBytes,
        Integer loopbackTimeoutMs) {

    private static final Set<String> HTTP_METHODS = Set.of(
            "GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS");

    /**
     * 缺省时只允许 GET，并转发 Authorization。MCP 入口默认只信本机 Host / Origin
     *
     * @param enabled 是否启用；配置缺省为 false
     * @param methods HTTP 方法白名单；空则只有 GET，大小写规范化，无效动词直接失败
     * @param include 路径白名单，Ant 风格；空则一个都不暴露
     * @param exclude 路径黑名单，优先于 include；扫描期对路由模板，回环期对实际请求路径再判一次
     * @param forwardHeaders 从 MCP 请求复制到回环请求的头；缺省含 Authorization；不是固定身份头
     * @param overrides 按路径模板和 HTTP 方法精确钉死工具名、说明或隐藏
     * @param loopbackConcurrency MCP 入口同时处理次数上限；缺省 16，用尽立即 503
     * @param loopbackThreads 回环附加 connector 的工作线程；缺省与入口名额相同。小于入口名额时请求会排队，出队后仍受票据截止时间约束
     * @param allowedHosts 允许的 Host 主机名；空则只有 127.0.0.1 / localhost / ::1。非空配置覆盖该默认值，不会再自动附上这三项。不把转发头当权威
     * @param allowedOrigins 额外允许的 Origin；空则只信同源。非空时同源仍然可用，再叠加精确白名单。反代必须显式配置，不读转发头
     * @param maxResponseBytes 回环响应正文上限，字节；缺省 1MiB，上限 16MiB
     * @param loopbackTimeoutMs 回环从发请求到读完正文的时限，毫秒；缺省 30000
     */
    public McpControllerProperties {
        methods = normalizeMethods(methods);
        include = include == null ? List.of() : List.copyOf(include);
        exclude = exclude == null ? List.of() : List.copyOf(exclude);
        forwardHeaders = forwardHeaders == null ? List.of("Authorization") : List.copyOf(forwardHeaders);
        overrides = overrides == null ? List.of() : List.copyOf(overrides);
        loopbackConcurrency = loopbackConcurrency == null || loopbackConcurrency < 1 ? 16 : loopbackConcurrency;
        loopbackThreads = loopbackThreads == null || loopbackThreads < 1 ? loopbackConcurrency : loopbackThreads;
        allowedHosts = normalizeHosts(allowedHosts);
        allowedOrigins = allowedOrigins == null ? List.of() : List.copyOf(allowedOrigins);
        maxResponseBytes = clampMaxResponseBytes(maxResponseBytes);
        loopbackTimeoutMs = loopbackTimeoutMs == null || loopbackTimeoutMs < 1 ? 30_000 : loopbackTimeoutMs;
    }

    /**
     * 防止 {@code maxResponseBytes + 1} 溢出，也避免无合理上限的整包读入
     *
     * @param configured 配置值；可空
     * @return 1 到 16MiB 之间的字节上限
     */
    static int clampMaxResponseBytes(Integer configured) {
        int value = configured == null || configured < 1 ? 1_048_576 : configured;
        return Math.min(value, 16 * 1024 * 1024);
    }

    /**
     * 把配置里的 HTTP 方法收成大写标准动词。空列表按只读 GET；无法识别的值拒绝启动
     *
     * @param methods 原始方法列表；可空
     * @return 去重后的大写方法；至少含 GET
     */
    static List<String> normalizeMethods(List<String> methods) {
        if (methods == null || methods.isEmpty()) {
            return List.of("GET");
        }
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        for (String raw : methods) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("mcp.controller.methods contains a blank HTTP method");
            }
            String verb = raw.trim().toUpperCase(Locale.ROOT);
            if (!HTTP_METHODS.contains(verb)) {
                throw new IllegalArgumentException("mcp.controller.methods contains invalid HTTP method: " + raw.trim());
            }
            normalized.add(verb);
        }
        return List.copyOf(normalized);
    }

    /**
     * 空配置落到本机回环主机名，避免示例默认接受任意 Host
     *
     * @param hosts 配置的主机名；可空
     * @return 小写主机名；缺省为本机回环
     */
    static List<String> normalizeHosts(List<String> hosts) {
        if (hosts == null || hosts.isEmpty()) {
            return List.of("127.0.0.1", "localhost", "::1");
        }
        List<String> normalized = new ArrayList<>();
        for (String raw : hosts) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("mcp.controller.allowed-hosts contains a blank host");
            }
            normalized.add(raw.trim().toLowerCase(Locale.ROOT));
        }
        return List.copyOf(normalized);
    }
}
