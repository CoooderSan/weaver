package io.ecochain.weaver.mcp.controller;

import java.util.concurrent.atomic.AtomicReference;

/**
 * 一次回环 Controller 调用的内部票据
 * <p>
 * 客户端断开或 {@code HttpClient} 超时不等于业务没执行。票据在排队之后、
 * {@code HandlerAdapter} 之前核对截止时间；未开始则可取消，已开始无法回滚
 */
public final class LoopbackCallTicket {

    enum State {
        PENDING,
        STARTED,
        EXPIRED
    }

    private final String id;
    private final ToolSpec spec;
    private final long deadlineNanos;
    private final AtomicReference<State> state = new AtomicReference<>(State.PENDING);

    /**
     * @param id 只由本进程签发的票据号；不可空
     * @param spec 扫描登记的映射；不可空
     * @param deadlineNanos 允许开始执行的截止时间，{@link System#nanoTime()}
     */
    LoopbackCallTicket(String id, ToolSpec spec, long deadlineNanos) {
        this.id = id;
        this.spec = spec;
        this.deadlineNanos = deadlineNanos;
    }

    /**
     * @return 回环请求头里的票据号
     */
    public String id() {
        return id;
    }

    /**
     * @return 这次调用对应的映射
     */
    ToolSpec spec() {
        return spec;
    }

    /**
     * @return true 表示业务方法已经获准开始，结果不可当作没发生
     */
    public boolean started() {
        return state.get() == State.STARTED;
    }

    /**
     * 排队结束、业务开始前调用。过期或已被取消时拒绝，不执行 Controller
     *
     * @return true 表示可以进入业务方法
     */
    boolean tryStart() {
        if (System.nanoTime() - deadlineNanos >= 0) {
            state.compareAndSet(State.PENDING, State.EXPIRED);
            return false;
        }
        return state.compareAndSet(State.PENDING, State.STARTED);
    }

    /**
     * 客户端超时或中断时，若尚未开始则作废票据，避免出队后仍执行
     *
     * @return true 表示本次比较成功把 PENDING 改成 EXPIRED；已经 EXPIRED 时为 false，不能据此当成已开始
     */
    public boolean expireIfPending() {
        return state.compareAndSet(State.PENDING, State.EXPIRED);
    }

    /**
     * 超时路径先作废尚未开始的票据。服务端已经 EXPIRED 仍算未开始；STARTED 不能回滚
     *
     * @return true 表示这次调用没有进入业务方法
     */
    public boolean timedOutBeforeStart() {
        expireIfPending();
        return state.get() != State.STARTED;
    }

    /**
     * @return true 表示票据仍可作为附加口的有效绑定（未作废）
     */
    boolean usable() {
        return state.get() != State.EXPIRED;
    }
}
