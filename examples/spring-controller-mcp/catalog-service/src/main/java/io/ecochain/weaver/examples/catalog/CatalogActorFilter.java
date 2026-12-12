package io.ecochain.weaver.examples.catalog;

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
 * 目录 API 的既有鉴权：只认调用方已经带上的头和值
 * <p>
 * 过滤器没有写死某个固定身份头名作为唯一凭证；{@code Authorization} 与 {@code X-Catalog-Actor}
 * 都只是调用方带来的值。MCP 端点不在 /api 下，因此不会被这条规则挡住。工具调用若要打到 Controller，
 * 必须由 starter 把调用方的头重放进来。{@code clerk} 是本地演示允许的合成值，不是生产凭证，也不代表真实用户
 */
public class CatalogActorFilter extends OncePerRequestFilter {

    static final String ACTOR_HEADER = "X-Catalog-Actor";
    /** 仅用于本地演示的合成身份，禁止当成真实服务账号 */
    static final String ALLOWED_ACTOR = "clerk";
    /** 原始 REQUEST 通过头校验后写下，ASYNC 再派发用来恢复 SecurityContext，不能凭 DispatcherType 开口 */
    private static final String ADMITTED_ACTOR = CatalogActorFilter.class.getName() + ".admittedActor";

    /**
     * /api 缺少允许的身份时直接 401，不进入 Controller
     *
     * @param request 当前请求；不可空
     * @param response 当前响应；拒绝时写入 401
     * @param filterChain 后续过滤器；通过鉴权时才会调用
     * @throws ServletException 下游失败时
     * @throws IOException 下游失败或写状态失败时
     */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        String uri = request.getRequestURI();
        if (uri == null || !uri.startsWith("/api/")) {
            filterChain.doFilter(request, response);
            return;
        }
        // Authorization 是 starter 默认转发的头；X-Catalog-Actor 给 Deployment 的非密 headers 用
        boolean bearer = ("Bearer " + ALLOWED_ACTOR).equals(request.getHeader("Authorization"));
        boolean actor = ALLOWED_ACTOR.equals(request.getHeader(ACTOR_HEADER));
        boolean admittedAsync = ALLOWED_ACTOR.equals(request.getAttribute(ADMITTED_ACTOR));
        if (!bearer && !actor && !admittedAsync) {
            response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
            return;
        }
        if (bearer || actor) {
            request.setAttribute(ADMITTED_ACTOR, ALLOWED_ACTOR);
        }
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                ALLOWED_ACTOR, null, List.of(new SimpleGrantedAuthority("ROLE_CLERK"))));
        SecurityContextHolder.setContext(context);
        try {
            filterChain.doFilter(request, response);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    /**
     * Callable / CompletableFuture 会再走一遍过滤链。必须把原始请求已承认的身份带回去，否则 Security 会把已开始的调用打成 403
     *
     * @return false 表示异步再派发仍要进入本过滤器
     */
    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        return false;
    }
}
