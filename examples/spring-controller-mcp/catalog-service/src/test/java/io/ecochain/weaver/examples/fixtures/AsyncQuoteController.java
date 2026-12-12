package io.ecochain.weaver.examples.fixtures;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 仅测试用的异步 POST。证明 REQUEST 与 ASYNC 两阶段都过门禁，副作用恰好一次
 */
@RestController
public class AsyncQuoteController {

    static final AtomicInteger callableHits = new AtomicInteger();
    static final AtomicInteger futureHits = new AtomicInteger();
    static final AtomicInteger countHits = new AtomicInteger();
    static final AtomicInteger slowHits = new AtomicInteger();
    static final CopyOnWriteArrayList<String> callablePhases = new CopyOnWriteArrayList<>();
    static final CopyOnWriteArrayList<String> futurePhases = new CopyOnWriteArrayList<>();

    /**
     * 每个用例开始时清零计数和阶段记录
     */
    public static void reset() {
        callableHits.set(0);
        futureHits.set(0);
        countHits.set(0);
        slowHits.set(0);
        callablePhases.clear();
        futurePhases.clear();
    }

    /**
     * @return Callable 接口被进入的次数
     */
    public static int callableHits() {
        return callableHits.get();
    }

    /**
     * @return CompletableFuture 接口被进入的次数
     */
    public static int futureHits() {
        return futureHits.get();
    }

    /**
     * @return 计数 POST 被进入的次数
     */
    public static int countHits() {
        return countHits.get();
    }

    /**
     * @return 慢接口被进入的次数
     */
    public static int slowHits() {
        return slowHits.get();
    }

    /**
     * REQUEST 阶段返回 Callable，真正正文在异步线程产生
     *
     * @return 稍后完成的 JSON
     */
    @PostMapping("/api/async/callable")
    public Callable<Map<String, Object>> callable() {
        callablePhases.add("request");
        callableHits.incrementAndGet();
        return () -> {
            callablePhases.add("async");
            return Map.of(
                    "kind", "callable",
                    "hits", callableHits.get(),
                    "phases", List.copyOf(callablePhases));
        };
    }

    /**
     * REQUEST 阶段返回未完成的 CompletableFuture
     *
     * @return 稍后完成的 JSON
     */
    @PostMapping("/api/async/future")
    public CompletableFuture<Map<String, Object>> future() {
        futurePhases.add("request");
        futureHits.incrementAndGet();
        return CompletableFuture.supplyAsync(() -> {
            futurePhases.add("async");
            return Map.of(
                    "kind", "future",
                    "hits", futureHits.get(),
                    "phases", List.copyOf(futurePhases));
        });
    }

    /**
     * 同步占用回环线程，给排队超时用例用。开始即计数，表示业务已进入
     *
     * @return 睡醒后的标记
     * @throws InterruptedException 等待被中断时
     */
    @PostMapping("/api/async/slow")
    public Map<String, Object> slow() throws InterruptedException {
        slowHits.incrementAndGet();
        Thread.sleep(5_000);
        return Map.of("kind", "slow", "hits", slowHits.get());
    }

    /**
     * 无等待的计数 POST，用来看排队超时是否执行过
     *
     * @return 当前次数
     */
    @PostMapping("/api/async/count")
    public Map<String, Object> count() {
        return Map.of("count", countHits.incrementAndGet());
    }
}
