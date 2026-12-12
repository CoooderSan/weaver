package io.ecochain.weaver.mcp.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.List;
import java.util.function.Supplier;

/**
 * 把白名单里的 Controller 注册成 MCP 工具
 * <p>
 * 默认关闭：把 HTTP 接口交给 Agent 是显式决定，不是默认行为。
 * 回环附加 connector 只绑 127.0.0.1 明文 HTTP，不跟随公共入口的 TLS 或外部绑定
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(prefix = "mcp.controller", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(McpControllerProperties.class)
public class McpControllerAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(McpControllerAutoConfiguration.class);
    private static final char PATH_SEP = '/';

    /**
     * @param mappings 主请求映射；不可空
     * @return 白名单扫描器
     */
    @Bean
    @ConditionalOnMissingBean
    public EndpointScanner endpointScanner(
            @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mappings) {
        return new EndpointScanner(mappings);
    }

    /**
     * @param properties 含 exclude 黑名单；不可空。运行时按实际请求路径再判一次
     * @param loopback 附加 connector；缺省表示当前不是嵌入式 Tomcat
     * @return 回环执行前核对 DispatcherServlet 最终 handler 的拦截器
     */
    @Bean
    @ConditionalOnMissingBean
    public ControllerHandlerGate controllerHandlerGate(McpControllerProperties properties,
                                                       ObjectProvider<LoopbackConnectorHolder> loopback) {
        return new ControllerHandlerGate(properties.exclude(), loopback);
    }

    /**
     * 拦截器挂到全部 HandlerMapping 上，包含 order 更小的 RouterFunctionMapping
     *
     * @param gate 绑定门禁；不可空
     * @return 把门禁登记进 MVC 拦截器链的配置
     */
    @Bean
    public WebMvcConfigurer controllerHandlerGateConfigurer(ControllerHandlerGate gate) {
        return new ControllerHandlerGateConfigurer(gate);
    }

    /**
     * @param properties 回环并发配置；不可空
     * @return MCP 入口同时处理名额
     */
    @Bean
    @ConditionalOnMissingBean
    public LoopbackBudget loopbackBudget(McpControllerProperties properties) {
        return new LoopbackBudget(properties.loopbackConcurrency());
    }

    /**
     * 只在嵌入式 Tomcat 上启用。Jetty / Undertow 没有这条附加 connector，不能安全做同步回环。
     * 附加口始终是 127.0.0.1 明文 HTTP，不跟随公共入口 TLS 或外部地址
     *
     * @param properties 回环并发与线程上限；不可空
     * @return 尚未启动的 127.0.0.1 connector
     */
    @Bean
    @ConditionalOnClass(name = "org.apache.catalina.startup.Tomcat")
    @ConditionalOnMissingBean
    public LoopbackConnectorHolder loopbackConnectorHolder(McpControllerProperties properties) {
        return new LoopbackConnectorHolder(properties.loopbackThreads());
    }

    /**
     * @param holder 附加 connector；不可空
     * @return 把回环 connector 加进嵌入式 Tomcat 的定制器
     */
    @Bean
    @ConditionalOnClass(name = "org.apache.catalina.startup.Tomcat")
    public WebServerFactoryCustomizer<TomcatServletWebServerFactory> mcpLoopbackConnector(
            LoopbackConnectorHolder holder) {
        return factory -> factory.addAdditionalTomcatConnectors(holder.connector());
    }

    /**
     * 附加 connector 不是第二个全站入口：没有有效绑定就 403，有绑定才走完整过滤链
     *
     * @param holder 附加 connector；不可空
     * @param gate 扫描时登记的绑定；不可空
     * @return 覆盖全部路径的入口守卫
     */
    @Bean
    @ConditionalOnClass(name = "org.apache.catalina.startup.Tomcat")
    public FilterRegistrationBean<LoopbackConnectorGuardFilter> loopbackConnectorGuardFilter(
            LoopbackConnectorHolder holder, ControllerHandlerGate gate) {
        FilterRegistrationBean<LoopbackConnectorGuardFilter> registration = new FilterRegistrationBean<>(
                new LoopbackConnectorGuardFilter(holder, gate));
        registration.setName("loopbackConnectorGuardFilter");
        registration.setOrder(Integer.MIN_VALUE);
        return registration;
    }

    /**
     * 启用时先要求 STREAMABLE，再与 Spring MVC RouterFunction 共用配置原值。尾斜杠、自定义路径都不改写
     *
     * @param environment 用来读 MCP 协议和端点路径
     * @return 路径匹配器
     */
    @Bean
    @ConditionalOnMissingBean
    public McpRequestPaths mcpRequestPaths(Environment environment) {
        McpStreamableTransportSupport.requireStreamable(environment);
        return new McpRequestPaths(mcpEndpoint(environment));
    }

    /**
     * 过载时写 503 并返回；通过时必须 {@code chain.doFilter}，不重建、不跳过容器 FilterChain
     *
     * @param budget 入口名额；不可空
     * @param mcpPaths MCP 传输路径匹配；不可空
     * @return 只包住 MCP 路径的过载过滤器
     */
    @Bean
    public FilterRegistrationBean<LoopbackAdmissionFilter> loopbackAdmissionFilter(LoopbackBudget budget,
                                                                                   McpRequestPaths mcpPaths) {
        FilterRegistrationBean<LoopbackAdmissionFilter> registration = new FilterRegistrationBean<>(
                new LoopbackAdmissionFilter(mcpPaths, budget));
        registration.setName("loopbackAdmissionFilter");
        registration.setAsyncSupported(true);
        registration.addUrlPatterns(McpRequestPaths.urlPatterns(mcpPaths.mcpPath()));
        registration.setOrder(Integer.MIN_VALUE + 3);
        return registration;
    }

    /**
     * 公共 MCP 入口校验 Host / Origin。不把转发头当权威，缺 Origin 的非浏览器客户端仍可进入
     *
     * @param properties 本机默认或显式白名单；不可空
     * @param mcpPaths MCP 传输路径匹配；不可空
     * @return 只包住 MCP 路径的入口过滤器
     */
    @Bean
    public FilterRegistrationBean<McpHttpEntranceFilter> mcpHttpEntranceFilter(McpControllerProperties properties,
                                                                               McpRequestPaths mcpPaths) {
        FilterRegistrationBean<McpHttpEntranceFilter> registration = new FilterRegistrationBean<>(
                new McpHttpEntranceFilter(mcpPaths, properties.allowedHosts(), properties.allowedOrigins()));
        registration.setName("mcpHttpEntranceFilter");
        registration.setAsyncSupported(true);
        registration.addUrlPatterns(McpRequestPaths.urlPatterns(mcpPaths.mcpPath()));
        registration.setOrder(Integer.MIN_VALUE + 1);
        return registration;
    }

    /**
     * 回环端口在附加 connector 真正监听之后才知道，所以每次调用再读
     *
     * @param scanner 白名单扫描器；不可空
     * @param properties 白名单配置；不可空
     * @param environment 用来读 context-path
     * @param gate 回环执行前的 handler 门闩；不可空
     * @param loopback Tomcat 附加 connector；缺省表示当前不是嵌入式 Tomcat
     * @return Spring AI 会收集的工具提供者
     */
    @Bean
    @ConditionalOnMissingBean(name = "controllerToolCallbackProvider")
    public ToolCallbackProvider controllerToolCallbackProvider(EndpointScanner scanner, McpControllerProperties properties,
                                                               Environment environment,
                                                               ControllerHandlerGate gate,
                                                               ObjectProvider<LoopbackConnectorHolder> loopback) {
        LoopbackConnectorHolder holder = loopback.getIfAvailable();
        if (holder == null) {
            throw new IllegalStateException(
                    "mcp.controller 回环隔离只支持嵌入式 Tomcat 附加 connector，当前容器没有 org.apache.catalina.startup.Tomcat");
        }
        Supplier<String> baseUrl = () -> {
            int port = holder.localPort();
            if (port <= 0) {
                throw new IllegalStateException("mcp loopback connector is not listening");
            }
            return "http://127.0.0.1:" + port
                    + normalizeContextPath(environment.getProperty("server.servlet.context-path", ""));
        };
        List<ToolSpec> specs = scanner.scan(properties);
        List<ToolCallback> tools = specs.stream()
                .map(spec -> (ToolCallback) new HttpToolCallback(spec, baseUrl, gate,
                        properties.maxResponseBytes(), properties.loopbackTimeoutMs()))
                .toList();
        for (ToolSpec spec : specs) {
            log.info("mcp-controller exposing {} {} as tool '{}'", spec.httpMethod(), spec.path(), spec.name());
        }
        if (tools.isEmpty()) {
            log.warn("mcp-controller is enabled but no endpoint matched include={} exclude={} methods={}",
                    properties.include(), properties.exclude(), properties.methods());
        }
        return ToolCallbackProvider.from(tools.toArray(ToolCallback[]::new));
    }

    /**
     * @param properties 转发头配置；不可空
     * @param mcpPaths MCP 传输路径匹配；不可空
     * @return 只在 MCP 路径上捕获头的过滤器
     */
    @Bean
    public FilterRegistrationBean<ToolHeaderFilter> toolHeaderFilter(McpControllerProperties properties,
                                                                      McpRequestPaths mcpPaths) {
        FilterRegistrationBean<ToolHeaderFilter> registration = new FilterRegistrationBean<>(
                new ToolHeaderFilter(properties.forwardHeaders(), mcpPaths));
        registration.addUrlPatterns(McpRequestPaths.urlPatterns(mcpPaths.mcpPath()));
        registration.setOrder(Integer.MIN_VALUE + 2);
        return registration;
    }

    /**
     * 未写时与 Spring AI 缺省 {@code /mcp} 一致。写了就校验后原样使用，不补、不删斜杠
     *
     * @param environment 配置来源；不可空
     * @return 与 RouterFunction 相同的精确路径
     */
    private static String mcpEndpoint(Environment environment) {
        return McpRequestPaths.requireExactEndpoint(
                environment.getProperty("spring.ai.mcp.server.streamable-http.mcp-endpoint"));
    }

    /**
     * @param raw context-path；可空
     * @return 空串，或只有一个前导斜杠且没有尾斜杠的路径
     */
    static String normalizeContextPath(String raw) {
        if (raw == null || raw.isEmpty() || "/".equals(raw)) {
            return "";
        }
        String path = ensureLeadingSlash(raw);
        while (path.length() > 1 && path.charAt(path.length() - 1) == PATH_SEP) {
            path = path.substring(0, path.length() - 1);
        }
        return path;
    }

    /**
     * @param path 路径；可空
     * @return 带前导斜杠的路径
     */
    static String ensureLeadingSlash(String path) {
        if (path == null || path.isEmpty() || path.charAt(0) == PATH_SEP) {
            return path == null ? "" : path;
        }
        return PATH_SEP + path;
    }
}
