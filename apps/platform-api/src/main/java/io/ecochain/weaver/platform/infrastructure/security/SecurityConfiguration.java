package io.ecochain.weaver.platform.infrastructure.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

@Configuration
public class SecurityConfiguration {
    /**
     * 仅 local 装配。生产 {@code !local} 是 deny-all，不需要调用方过滤器。
     *
     * @param invokers 调用方凭证解析；不可空
     * @return 仅在无管理主体时写入 ROLE_INVOKER 的过滤器
     */
    @Bean
    @Profile("local")
    InvokerCredentialAuthenticationFilter invokerCredentialAuthenticationFilter(
            io.ecochain.weaver.platform.application.invocation.InvokerService invokers) {
        return new InvokerCredentialAuthenticationFilter(invokers);
    }

    @Bean
    @Profile("local")
    SecurityFilterChain localSecurity(HttpSecurity http,
                                      @Value("${weaver.platform.local.user-token}") String userToken,
                                      @Value("${weaver.platform.local.runtime-token}") String runtimeToken,
                                      InvokerCredentialAuthenticationFilter invokerFilter)
            throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterBefore(new LocalIdentityFilter(userToken, runtimeToken), AnonymousAuthenticationFilter.class)
                .addFilterAfter(invokerFilter, LocalIdentityFilter.class)
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/actuator/health", "/actuator/info").permitAll()
                        .requestMatchers("/internal/**").hasRole("RUNTIME")
                        // 外部调用入口允许匿名到达控制器，以便缺失凭证仍能落 401 链
                        .requestMatchers("/api/v1/invocations/**").permitAll()
                        .requestMatchers("/api/v1/runs/*", "/api/v1/runs/*/events").hasAnyRole("PLATFORM_USER", "INVOKER")
                        .requestMatchers("/api/**").hasRole("PLATFORM_USER")
                        .anyRequest().denyAll())
                .build();
    }

    @Bean
    @Profile("!local")
    SecurityFilterChain productionFailClosed(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/actuator/health", "/actuator/info").permitAll()
                        .anyRequest().denyAll())
                .build();
    }

    static final class LocalIdentityFilter extends OncePerRequestFilter {
        private final String userToken;
        private final String runtimeToken;

        LocalIdentityFilter(String userToken, String runtimeToken) {
            if (userToken.equals(runtimeToken)) throw new IllegalArgumentException("local credentials must be distinct");
            this.userToken = userToken;
            this.runtimeToken = runtimeToken;
        }

        /**
         * 无状态 Bearer 必须在 DeferredResult 二次分发时再读 Authorization
         * 否则等待收口跑在新线程上会变成匿名 403
         *
         * @return 始终过滤异步分发
         */
        @Override
        protected boolean shouldNotFilterAsyncDispatch() {
            return false;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                        FilterChain chain) throws ServletException, IOException {
            if (request.getRequestURI().startsWith("/internal/")) {
                String authorization = request.getHeader(HttpHeaders.AUTHORIZATION);
                String runtimeId = request.getHeader("X-Weaver-Runtime-Id");
                if (("Bearer " + runtimeToken).equals(authorization) && runtimeId != null) {
                    authenticate("runtime:" + runtimeId, "ROLE_RUNTIME");
                }
            } else if (request.getRequestURI().startsWith("/api/")
                    && ("Bearer " + userToken).equals(request.getHeader(HttpHeaders.AUTHORIZATION))) {
                authenticate("local-developer", "ROLE_PLATFORM_USER");
            }
            chain.doFilter(request, response);
        }

        private static void authenticate(String principal, String role) {
            SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                    principal, null, List.of(new SimpleGrantedAuthority(role))));
        }
    }
}
