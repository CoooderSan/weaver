package io.ecochain.weaver.mcp.controller;

import jakarta.servlet.DispatcherType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * ASYNC 再派发不得重新 tryStart，也不得只凭 DispatcherType 给未过门禁的请求开口
 */
class ControllerHandlerGateAsyncTest {

    private ControllerHandlerGate gate;
    private HandlerMethod handler;
    private ToolSpec spec;

    /**
     * 每例一张新门禁和可匹配的 HandlerMethod
     *
     * @throws Exception 反射失败时
     */
    @BeforeEach
    void setUp() throws Exception {
        LoopbackConnectorHolder holder = mock(LoopbackConnectorHolder.class);
        when(holder.received(any())).thenReturn(true);
        @SuppressWarnings("unchecked")
        ObjectProvider<LoopbackConnectorHolder> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(holder);
        gate = new ControllerHandlerGate(List.of(), provider);
        SampleController controller = new SampleController();
        handler = new HandlerMethod(controller, SampleController.class.getMethod("post"));
        spec = new ToolSpec(
                "AsyncQuote_callable",
                "post",
                "POST",
                "/api/async/callable",
                List.of(),
                SampleController.class.getName(),
                handler.getMethod().toGenericString());
    }

    /**
     * ERROR 再派发保持放行，不改未开始票据截止语义
     *
     * @throws Exception 拦截器失败时
     */
    @Test
    void errorDispatchStillPassesWithoutStartingATicket() throws Exception {
        LoopbackCallTicket ticket = gate.admit(spec, System.nanoTime() + 10_000_000_000L);
        MockHttpServletRequest request = boundRequest(DispatcherType.ERROR, ticket.id());
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertThat(gate.preHandle(request, response, handler)).isTrue();
        assertThat(ticket.started()).isFalse();
        assertThat(response.getStatus()).isNotEqualTo(409);
    }

    /**
     * 尚未通过门禁的 ASYNC 请求即使带着有效票据号也是 409，票据不得被标成 STARTED
     *
     * @throws Exception 拦截器失败时
     */
    @Test
    void asyncWithoutPriorStartIsRejectedAndDoesNotTryStart() throws Exception {
        LoopbackCallTicket ticket = gate.admit(spec, System.nanoTime() + 10_000_000_000L);
        MockHttpServletRequest request = boundRequest(DispatcherType.ASYNC, ticket.id());
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertThat(gate.preHandle(request, response, handler)).isFalse();
        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(ticket.started()).isFalse();
    }

    /**
     * 只在请求上伪造 STARTED 标记、票据仍是 PENDING 时，ASYNC 仍不得开口
     *
     * @throws Exception 拦截器失败时
     */
    @Test
    void asyncAttributeWithoutStartedTicketIsRejected() throws Exception {
        LoopbackCallTicket ticket = gate.admit(spec, System.nanoTime() + 10_000_000_000L);
        MockHttpServletRequest request = boundRequest(DispatcherType.ASYNC, ticket.id());
        request.setAttribute(ControllerHandlerGate.STARTED_ON_REQUEST, ticket.id());
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertThat(gate.preHandle(request, response, handler)).isFalse();
        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(ticket.started()).isFalse();
    }

    /**
     * 原始 REQUEST 通过后，同一请求的 ASYNC 再派发可以写结果，且不会再次 tryStart
     *
     * @throws Exception 拦截器失败时
     */
    @Test
    void asyncContinuesOnlyAfterTheSameRequestStarted() throws Exception {
        LoopbackCallTicket ticket = gate.admit(spec, System.nanoTime() + 10_000_000_000L);
        MockHttpServletRequest request = boundRequest(DispatcherType.REQUEST, ticket.id());
        MockHttpServletResponse first = new MockHttpServletResponse();
        assertThat(gate.preHandle(request, first, handler)).isTrue();
        assertThat(ticket.started()).isTrue();

        request.setDispatcherType(DispatcherType.ASYNC);
        MockHttpServletResponse second = new MockHttpServletResponse();
        assertThat(gate.preHandle(request, second, handler)).isTrue();
        assertThat(ticket.started()).isTrue();
        assertThat(second.getStatus()).isNotEqualTo(409);
    }

    /**
     * 另一请求即使拿到已 STARTED 的票据号，没有本请求标记也不能借 ASYNC 开口
     *
     * @throws Exception 拦截器失败时
     */
    @Test
    void unexpectedAsyncOnAnotherRequestIsNotAuthorized() throws Exception {
        LoopbackCallTicket ticket = gate.admit(spec, System.nanoTime() + 10_000_000_000L);
        MockHttpServletRequest original = boundRequest(DispatcherType.REQUEST, ticket.id());
        assertThat(gate.preHandle(original, new MockHttpServletResponse(), handler)).isTrue();

        MockHttpServletRequest other = boundRequest(DispatcherType.ASYNC, ticket.id());
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertThat(gate.preHandle(other, response, handler)).isFalse();
        assertThat(response.getStatus()).isEqualTo(409);
    }

    /**
     * 未开始的过期票据在首次派发仍按截止拒绝，不进入 STARTED
     *
     * @throws Exception 拦截器失败时
     */
    @Test
    void requestDispatchStillExpiresPendingTickets() throws Exception {
        LoopbackCallTicket ticket = gate.admit(spec, System.nanoTime() - 1);
        MockHttpServletRequest request = boundRequest(DispatcherType.REQUEST, ticket.id());
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertThat(gate.preHandle(request, response, handler)).isFalse();
        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(ticket.started()).isFalse();
    }

    /**
     * @param type 派发类型
     * @param ticketId 绑定头
     * @return 可匹配样例映射的请求
     */
    private MockHttpServletRequest boundRequest(DispatcherType type, String ticketId) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/async/callable");
        request.setDispatcherType(type);
        request.addHeader(ControllerHandlerGate.HEADER, ticketId);
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/api/async/callable");
        return request;
    }

    /**
     * 与票据登记一致的样例 handler
     */
    static class SampleController {
        /**
         * @return 固定正文
         */
        public Map<String, String> post() {
            return Map.of("ok", "1");
        }
    }
}
