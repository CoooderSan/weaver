package io.ecochain.weaver.examples.catalog;

import io.ecochain.weaver.mcp.controller.McpRequestPaths;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;

/**
 * 示例的鉴权链。业务接口要身份，MCP 传输端点本身不替代这层判断
 */
@Configuration
public class CatalogSecurityConfig {

    /**
     * CSRF 只豁免当前 MCP 传输路径和 JSON API。鉴权仍看调用方带来的头，不在这里写死身份
     *
     * @param http Spring Security 构造器；不可空
     * @param mcpPaths Starter 提供的精确 MCP 路径；Starter 关闭时可空
     * @return 无状态的过滤器链
     * @throws Exception 安全配置无法构建时
     */
    @Bean
    public SecurityFilterChain catalogSecurity(HttpSecurity http, ObjectProvider<McpRequestPaths> mcpPaths)
            throws Exception {
        McpRequestPaths paths = mcpPaths.getIfAvailable();
        String mcp = paths == null ? "/mcp" : paths.mcpPath();
        // Starter 关闭时没有精确路径 bean，CSRF 仍豁免默认 /mcp 与 API。Starter 启用时必须与 mcp-endpoint 原值一致
        http.csrf(csrf -> csrf.ignoringRequestMatchers(mcp, "/api/**"));
        http.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS));
        // MCP 传输端点本身不鉴权。/api 仍要经过 CatalogActorFilter
        http.authorizeHttpRequests(auth -> auth
                .requestMatchers("/api/**").authenticated()
                .anyRequest().permitAll());
        http.addFilterBefore(new CatalogActorFilter(), AuthorizationFilter.class);
        return http.build();
    }
}
