package io.ecochain.weaver.platform.infrastructure.security;

import io.ecochain.weaver.platform.application.invocation.Invoker;
import io.ecochain.weaver.platform.application.invocation.InvokerAccessException;
import io.ecochain.weaver.platform.application.invocation.InvokerInvocationGuard;
import io.ecochain.weaver.platform.application.invocation.InvokerService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

/**
 * 仅在尚未建立管理主体时，把已验证的调用方凭证变成 ROLE_INVOKER。
 * 无效凭证不在此认证，留给控制器记 401 链。不得把调用方升级为 PLATFORM_USER。
 */
public class InvokerCredentialAuthenticationFilter extends OncePerRequestFilter {
    private final InvokerService invokers;

    /**
     * @param invokers 凭证解析；不可空
     */
    public InvokerCredentialAuthenticationFilter(InvokerService invokers) {
        this.invokers = invokers;
    }

    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var current = SecurityContextHolder.getContext().getAuthentication();
        if (current != null && current.getAuthorities().stream()
                .anyMatch(authority -> "ROLE_PLATFORM_USER".equals(authority.getAuthority()))) {
            chain.doFilter(request, response);
            return;
        }
        String secret = request.getHeader(InvokerInvocationGuard.HEADER);
        if (secret != null && !secret.isBlank()) {
            try {
                Invoker invoker = invokers.authenticate(secret.trim());
                SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                        "invoker:" + invoker.id(), null, List.of(new SimpleGrantedAuthority("ROLE_INVOKER"))));
            } catch (InvokerAccessException ignored) {
                // 无效凭证保持匿名，由调用入口落 401 链，不在过滤器里泄露差异
            }
        }
        chain.doFilter(request, response);
    }
}
