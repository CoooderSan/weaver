package io.ecochain.weaver.examples.catalog;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import io.ecochain.weaver.mcp.controller.McpRequestPaths;

import java.util.EnumSet;

/**
 * 本地演示用的合成过滤器：核对容器原链仍调度普通 Filter Bean、同序登记、以及非 REQUEST / 停用映射
 * <p>
 * 不读取、不记录凭据。Starter 不得靠重放 RegistrationBean 来代替容器语义
 */
@Configuration
@ConditionalOnProperty(prefix = "mcp.controller", name = "enabled", havingValue = "true")
public class CatalogDemoFilterConfig {

    /**
     * Spring Boot 会把普通 Filter Bean 包成临时登记，它不是 AbstractFilterRegistrationBean 类型的 Spring Bean
     *
     * @param mcpPaths 与 RouterFunction 相同的精确 MCP 路径；不可空
     * @return 普通 Filter Bean
     */
    @Bean
    @Order(Ordered.LOWEST_PRECEDENCE)
    public Filter catalogPlainChainFilter(McpRequestPaths mcpPaths) {
        return new CatalogChainSentinelFilter(mcpPaths, "reject-plain", "plain");
    }

    /**
     * @param mcpPaths 与 RouterFunction 相同的精确 MCP 路径；不可空
     * @return 同优先级、先登记的 sentinel
     */
    @Bean
    public FilterRegistrationBean<CatalogChainSentinelFilter> catalogSameOrderBeforeFilter(McpRequestPaths mcpPaths) {
        FilterRegistrationBean<CatalogChainSentinelFilter> registration = new FilterRegistrationBean<>(
                new CatalogChainSentinelFilter(mcpPaths, "reject-entry", "before"));
        registration.setName("catalogSameOrderBeforeFilter");
        registration.setOrder(Ordered.LOWEST_PRECEDENCE);
        return registration;
    }

    /**
     * @param mcpPaths 与 RouterFunction 相同的精确 MCP 路径；不可空
     * @return 同优先级、后登记的 sentinel
     */
    @Bean
    public FilterRegistrationBean<CatalogChainSentinelFilter> catalogSameOrderAfterFilter(McpRequestPaths mcpPaths) {
        FilterRegistrationBean<CatalogChainSentinelFilter> registration = new FilterRegistrationBean<>(
                new CatalogChainSentinelFilter(mcpPaths, "reject", "after"));
        registration.setName("catalogSameOrderAfterFilter");
        registration.setOrder(Ordered.LOWEST_PRECEDENCE);
        return registration;
    }

    /**
     * 停用的登记不得参与 REQUEST 调度
     *
     * @param mcpPaths 与 RouterFunction 相同的精确 MCP 路径；不可空
     * @return enabled=false 的 sentinel
     */
    @Bean
    public FilterRegistrationBean<CatalogChainSentinelFilter> catalogDisabledChainFilter(McpRequestPaths mcpPaths) {
        FilterRegistrationBean<CatalogChainSentinelFilter> registration = new FilterRegistrationBean<>(
                new CatalogChainSentinelFilter(mcpPaths, "reject-disabled", "disabled"));
        registration.setName("catalogDisabledChainFilter");
        registration.setEnabled(false);
        registration.setOrder(Ordered.LOWEST_PRECEDENCE);
        return registration;
    }

    /**
     * 只挂 ASYNC 分发的过滤器，普通 REQUEST 初始化不得被它拒绝
     *
     * @param mcpPaths 与 RouterFunction 相同的精确 MCP 路径；不可空
     * @return dispatcherTypes 仅 ASYNC 的 sentinel
     */
    @Bean
    public FilterRegistrationBean<CatalogChainSentinelFilter> catalogAsyncOnlyChainFilter(McpRequestPaths mcpPaths) {
        FilterRegistrationBean<CatalogChainSentinelFilter> registration = new FilterRegistrationBean<>(
                new CatalogChainSentinelFilter(mcpPaths, "reject-async", "async"));
        registration.setName("catalogAsyncOnlyChainFilter");
        registration.setDispatcherTypes(EnumSet.of(DispatcherType.ASYNC));
        registration.setOrder(Ordered.LOWEST_PRECEDENCE);
        return registration;
    }
}
