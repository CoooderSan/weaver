package io.ecochain.weaver.mcp.controller;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 附加 connector 上没有有效绑定的请求直接拒绝，不把它当成第二个全站 HTTP 入口
 * <p>
 * 入口只看容器真实 connector，不看客户端头。有有效绑定的请求仍走完整应用过滤链，
 * 由 handler 门闩把命中约束到已登记工具，不能直达 MCP 或其他未登记路由
 */
public class LoopbackConnectorGuardFilter extends OncePerRequestFilter {

    private final LoopbackConnectorHolder loopback;
    private final ControllerHandlerGate gate;

    /**
     * @param loopback 附加 connector；不可空
     * @param gate 本次调用票据；不可空
     */
    public LoopbackConnectorGuardFilter(LoopbackConnectorHolder loopback, ControllerHandlerGate gate) {
        this.loopback = loopback;
        this.gate = gate;
    }

    /**
     * 公共 connector 上的请求原样放行，包括 /mcp、/health 和未登记的业务路由
     *
     * @param request 当前请求；不可空
     * @return true 表示不是附加 connector，本过滤器不处理
     */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !loopback.received(request);
    }

    /**
     * ASYNC 再派发由 {@link ControllerHandlerGate} 按本请求已 STARTED 的票据放行；这里不再用缺头当成新入口
     *
     * @return true 表示异步再派发不经过本过滤器
     */
    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        return true;
    }

    /**
     * 附加 connector 上必须带本进程登记过的绑定号，否则 403 并停止链
     *
     * @param request 附加 connector 上的请求；不可空
     * @param response 拒绝时写入 403
     * @param chain 有有效绑定时必须调用的容器链
     */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String binding = request.getHeader(ControllerHandlerGate.HEADER);
        if ((binding == null || binding.isBlank()) && request.getAttribute(ControllerHandlerGate.STARTED_ON_REQUEST) instanceof String started) {
            binding = started;
        }
        if (!gate.registered(binding)) {
            if (!response.isCommitted()) {
                response.sendError(HttpServletResponse.SC_FORBIDDEN, "mcp loopback requires a registered binding");
            }
            return;
        }
        chain.doFilter(request, response);
    }
}
