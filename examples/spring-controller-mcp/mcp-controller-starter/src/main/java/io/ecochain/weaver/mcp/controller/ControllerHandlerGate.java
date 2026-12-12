package io.ecochain.weaver.mcp.controller;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.util.UrlPathHelper;
import org.springframework.web.util.pattern.PathPattern;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 在 DispatcherServlet 已经选定最终 handler、业务方法尚未执行时核对绑定
 * <p>
 * 核对的是拦截器收到的那个 handler，也就是本次派发胜出的 HandlerMapping 的结果。
 * 不再单独调用 RequestMappingHandlerMapping：更高优先级的 RouterFunction 会先被选中，
 * 只问注解映射会放行，实际执行的却不是登记的 Controller。
 * exclude 同时作用于扫描到的路由模板和这次请求的实际路径，避免路径变量填上之后绕过黑名单
 */
public class ControllerHandlerGate implements HandlerInterceptor {

    private static final Logger log = LoggerFactory.getLogger(ControllerHandlerGate.class);
    private static final AntPathMatcher MATCHER = new AntPathMatcher();
    private static final UrlPathHelper PATHS = new UrlPathHelper();

    /**
     * 只由工具回环设置。不放进 forward-headers，避免 MCP 客户端指定要执行的映射
     */
    public static final String HEADER = "X-Weaver-Controller-Binding";

    /**
     * 原始 REQUEST 在映射/连接器校验并 tryStart 成功后写在同一请求上。
     * ASYNC 再派发只认这个标记，不能靠 DispatcherType 或票据号单独开口
     */
    static final String STARTED_ON_REQUEST = ControllerHandlerGate.class.getName() + ".startedTicket";

    private final ConcurrentMap<String, LoopbackCallTicket> tickets = new ConcurrentHashMap<>();
    private final List<String> exclude;
    private final ObjectProvider<LoopbackConnectorHolder> loopback;

    /**
     * 没有 exclude 时只核对 handler 与模板
     */
    public ControllerHandlerGate() {
        this(List.of());
    }

    /**
     * @param exclude 路径黑名单，Ant 风格；可空，空则不做实际路径排除。扫描期仍由 EndpointScanner 处理模板
     */
    public ControllerHandlerGate(List<String> exclude) {
        this(exclude, null);
    }

    /**
     * @param exclude 路径黑名单，Ant 风格；可空，空则不做实际路径排除
     * @param loopback 附加 connector；可空，空则不按入口收窄
     */
    public ControllerHandlerGate(List<String> exclude, ObjectProvider<LoopbackConnectorHolder> loopback) {
        this.exclude = exclude == null ? List.of() : List.copyOf(exclude);
        this.loopback = loopback;
    }

    /**
     * 附加口只接受尚未作废的本次调用票据，不接受客户端自造的绑定号
     *
     * @param binding 回环请求头；可空
     * @return true 表示本进程仍承认这张票据
     */
    public boolean registered(String binding) {
        if (binding == null || binding.isBlank()) {
            return false;
        }
        LoopbackCallTicket ticket = tickets.get(binding);
        return ticket != null && ticket.usable();
    }

    /**
     * 为这一次回环签发短命票据。调用结束必须 {@link #release(String)}，避免头和截止时间泄漏
     *
     * @param spec 扫描时留下的那个映射；不可空
     * @param deadlineNanos 允许开始执行的截止时间，{@link System#nanoTime()}
     * @return 回环请求要带上的票据
     */
    public LoopbackCallTicket admit(ToolSpec spec, long deadlineNanos) {
        LoopbackCallTicket ticket = new LoopbackCallTicket(UUID.randomUUID().toString(), spec, deadlineNanos);
        tickets.put(ticket.id(), ticket);
        return ticket;
    }

    /**
     * 调用结束后丢掉票据，不再作为附加口的有效绑定
     *
     * @param binding 票据号；可空
     */
    public void release(String binding) {
        if (binding != null && !binding.isBlank()) {
            tickets.remove(binding);
        }
    }

    /**
     * DispatcherServlet 在调用 HandlerAdapter 之前进入这里。handler 就是最终选中的对象。
     * 首次派发先核对映射与真实附加连接器，再原子 tryStart；ASYNC 再派发只放行本请求已 STARTED 的同一张票据，不得再次 tryStart
     *
     * @param request 当前请求；不可空
     * @param response 不匹配或未开始超时写成 409；附加口无绑定写成 403
     * @param handler 本次派发胜出的 handler；可能是 HandlerMethod，也可能是 RouterFunction
     * @return false 表示不再执行业务
     */
    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        // sendError 会再派发到 /error。那一次不是业务 handler，不能把原来的状态改掉
        if (request.getDispatcherType() == DispatcherType.ERROR) {
            return true;
        }
        String binding = bindingId(request);
        if (binding == null || binding.isBlank()) {
            // 附加 connector 上没有绑定的请求不能当普通入口放行；公共 connector 保持原样
            if (receivedOnLoopback(request)) {
                response.sendError(HttpServletResponse.SC_FORBIDDEN);
                return false;
            }
            return true;
        }
        LoopbackCallTicket ticket = tickets.get(binding);
        if (ticket == null) {
            log.debug("mcp controller ticket rejected before execution");
            response.sendError(HttpServletResponse.SC_CONFLICT);
            return false;
        }
        if (request.getDispatcherType() == DispatcherType.ASYNC) {
            return allowStartedAsync(request, response, handler, ticket);
        }
        if (!mappingAndConnectorMatch(request, response, handler, ticket)) {
            return false;
        }
        // 核对通过后、业务 handler 之前：过期或已作废则拒绝，成功则原子进入 STARTED
        if (!ticket.tryStart()) {
            log.debug("mcp controller ticket rejected before execution");
            response.sendError(HttpServletResponse.SC_CONFLICT);
            return false;
        }
        request.setAttribute(STARTED_ON_REQUEST, ticket.id());
        return true;
    }

    /**
     * 绑定号来自回环头。ASYNC 再派发可能看不到原头，只接受本请求已经 STARTED 时写下的标记，不能凭 DispatcherType 发明一张票
     *
     * @param request 当前请求；不可空
     * @return 票据号；没有时为 null
     */
    private static String bindingId(HttpServletRequest request) {
        String binding = request.getHeader(HEADER);
        if (binding != null && !binding.isBlank()) {
            return binding;
        }
        if (request.getDispatcherType() != DispatcherType.ASYNC) {
            return binding;
        }
        Object marked = request.getAttribute(STARTED_ON_REQUEST);
        return marked instanceof String id && !id.isBlank() ? id : null;
    }

    /**
     * Callable / CompletableFuture 会再进一次 DispatcherServlet。只允许原始请求已经通过门禁并 STARTED 的同一张票据继续，不重新 tryStart
     *
     * @param request ASYNC 再派发；不可空
     * @param response 未获授权时写成 409
     * @param handler 本次再派发胜出的 handler；不可空
     * @param ticket 绑定头对应的票据；不可空
     * @return true 表示可以写出异步结果
     */
    private boolean allowStartedAsync(HttpServletRequest request, HttpServletResponse response, Object handler,
                                      LoopbackCallTicket ticket) throws Exception {
        Object marked = request.getAttribute(STARTED_ON_REQUEST);
        // 不能单凭 ASYNC 或票据已存在开口：必须是本请求先前校验并 STARTED 的那张票
        if (!(marked instanceof String startedId) || !startedId.equals(ticket.id()) || !ticket.started()) {
            log.debug("mcp controller unexpected async dispatch rejected");
            response.sendError(HttpServletResponse.SC_CONFLICT);
            return false;
        }
        return mappingAndConnectorMatch(request, response, handler, ticket);
    }

    /**
     * 映射与真实附加连接器必须同时成立。失败时不改票据状态
     *
     * @param request 当前请求；不可空
     * @param response 拒绝时写成 409
     * @param handler 胜出的 handler；不可空
     * @param ticket 本次绑定；不可空
     * @return true 表示可以继续
     */
    private boolean mappingAndConnectorMatch(HttpServletRequest request, HttpServletResponse response, Object handler,
                                             LoopbackCallTicket ticket) throws Exception {
        String mismatch = mismatch(request, ticket.spec(), handler);
        if (mismatch != null) {
            log.debug("mcp controller binding rejected: {}", mismatch);
            response.sendError(HttpServletResponse.SC_CONFLICT);
            return false;
        }
        if (!receivedOnLoopback(request)) {
            log.debug("mcp controller binding rejected: not loopback connector");
            response.sendError(HttpServletResponse.SC_CONFLICT);
            return false;
        }
        return true;
    }

    /**
     * @param request 当前请求；不可空
     * @return true 表示容器是从附加 connector 接到这个请求的
     */
    private boolean receivedOnLoopback(HttpServletRequest request) {
        LoopbackConnectorHolder holder = loopback == null ? null : loopback.getIfAvailable();
        return holder != null && holder.received(request);
    }

    /**
     * 实际请求路径命中 exclude 时拒绝，即使扫描时模板曾被放行。
     * 仍要求最终 handler、HTTP 方法和路由模板与扫描登记一致
     *
     * @param request 当前请求；不可空
     * @param expected 票据上的映射；不可空
     * @param handler DispatcherServlet 最终选中的 handler；不可空
     * @return 拒绝原因；放行时为 null
     */
    private String mismatch(HttpServletRequest request, ToolSpec expected, Object handler) {
        if (!expected.httpMethod().equalsIgnoreCase(request.getMethod())) {
            return "method " + request.getMethod();
        }
        String actualPath = PATHS.getPathWithinApplication(request);
        if (excluded(actualPath)) {
            return "excluded-path " + actualPath;
        }
        if (!(handler instanceof HandlerMethod method)) {
            return "handler " + (handler == null ? "null" : handler.getClass().getName());
        }
        String pattern = patternText(request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE));
        if (expected.beanType().equals(method.getBeanType().getName())
                && expected.methodSignature().equals(method.getMethod().toGenericString())
                && expected.path().equals(pattern)) {
            return null;
        }
        return "bean " + method.getBeanType().getName() + " pattern [" + pattern + "] expected [" + expected.path() + "]";
    }

    /**
     * @param actualPath 去掉 context-path 后的实际请求路径；可空
     * @return true 表示命中 exclude，即使模板在 include 里
     */
    private boolean excluded(String actualPath) {
        if (actualPath == null || actualPath.isEmpty() || exclude.isEmpty()) {
            return false;
        }
        return exclude.stream().anyMatch(pattern -> MATCHER.match(pattern, actualPath));
    }

    /**
     * @param attribute 胜出映射写下的最佳模板；可能是 PathPattern 或字符串
     * @return 模板文本；没有时为空串
     */
    private static String patternText(Object attribute) {
        if (attribute instanceof PathPattern pattern) {
            return pattern.getPatternString();
        }
        return attribute == null ? "" : attribute.toString();
    }
}
