package io.ecochain.weaver.mcp.controller;

import java.util.concurrent.Semaphore;

/**
 * MCP 入口同时处理的名额
 * <p>
 * 名额用尽时立即拒绝并回 503，不把请求堆进无界队列。回环 HTTP 走独立 Tomcat connector，
 * 不再用池外线程重放过滤器链
 */
public final class LoopbackBudget {

    private final Semaphore permits;

    /**
     * @param concurrency 同时进入 MCP 入口的次数上限；小于 1 时按 1
     */
    public LoopbackBudget(int concurrency) {
        this.permits = new Semaphore(Math.max(1, concurrency));
    }

    /**
     * 尝试占用一个入口名额，满时立即失败，由调用方回 503
     *
     * @return true 表示拿到名额
     */
    public boolean tryAcquire() {
        return permits.tryAcquire();
    }

    /**
     * 归还一个入口名额
     */
    public void release() {
        permits.release();
    }
}
