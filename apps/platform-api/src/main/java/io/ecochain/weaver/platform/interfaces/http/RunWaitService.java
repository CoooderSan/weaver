package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.application.ResourceNotFoundException;
import io.ecochain.weaver.platform.application.invocation.RunBecameTerminal;
import io.ecochain.weaver.platform.application.invocation.WaitSeconds;
import io.ecochain.weaver.platform.domain.model.Run;
import io.ecochain.weaver.platform.domain.repository.PlatformRepository;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.context.request.async.DeferredResult;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 把 by-key 创建后的短等待挂在 DeferredResult 上，用终态事件而不是请求线程轮询收口
 */
@Component
public class RunWaitService {
    private final ConcurrentHashMap<UUID, CopyOnWriteArrayList<WaitHandle>> waiters = new ConcurrentHashMap<>();
    private final PlatformRepository platform;
    private final ObjectMapper json;

    /**
     * @param platform 直接读 Run 快照，避免超时线程走鉴权
     * @param json     与 GET 投影共用的解析器
     */
    public RunWaitService(PlatformRepository platform, ObjectMapper json) {
        this.platform = platform;
        this.json = json;
    }

    /**
     * 开始等待指定 Run 进入终态
     *
     * @param runId 已创建或重放得到的 Run
     * @param wait  1–30 秒；超时后若仍非终态则 202
     * @return 尚未完成的异步结果；若注册瞬间已终态会立即 setResult
     */
    public DeferredResult<ResponseEntity<ApiDtos.RunResponse>> await(UUID runId, WaitSeconds wait) {
        DeferredResult<ResponseEntity<ApiDtos.RunResponse>> deferred = new DeferredResult<>(wait.timeoutMillis());
        WaitHandle handle = new WaitHandle(runId, deferred);
        waiters.computeIfAbsent(runId, ignored -> new CopyOnWriteArrayList<>()).add(handle);
        deferred.onTimeout(() -> finish(handle, true));
        deferred.onCompletion(() -> remove(handle));
        // 终态可能在注册前已经提交，补一次读取避免空等满 N 秒
        finish(handle, false);
        return deferred;
    }

    /**
     * 容器或测试触发超时：仍非终态则 202，已终态则仍给 200
     *
     * @param runId 正在等待的 Run
     */
    public void expire(UUID runId) {
        CopyOnWriteArrayList<WaitHandle> handles = waiters.get(runId);
        if (handles == null) {
            return;
        }
        for (WaitHandle handle : handles) {
            finish(handle, true);
        }
    }

    /**
     * 仓库在事务提交后通知等待方；无事务时 fallback 立即投递
     *
     * @param event 已持久化终态的 Run
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onTerminal(RunBecameTerminal event) {
        CopyOnWriteArrayList<WaitHandle> handles = waiters.get(event.runId());
        if (handles == null) {
            return;
        }
        for (WaitHandle handle : handles) {
            finish(handle, false);
        }
    }

    /**
     * 按当前快照收口一次等待：非终态且未超时则继续挂起
     *
     * @param handle   正在等待的请求
     * @param timedOut true 表示容器或测试触发超时
     */
    private void finish(WaitHandle handle, boolean timedOut) {
        ApiDtos.RunResponse body;
        try {
            body = snapshot(handle.runId());
        } catch (RuntimeException failure) {
            handle.deferred().setErrorResult(failure);
            return;
        }
        boolean terminal = isTerminal(body.status());
        if (!timedOut && !terminal) {
            return;
        }
        HttpStatus status = timedOut && !terminal ? HttpStatus.ACCEPTED : HttpStatus.OK;
        handle.deferred().setResult(ResponseEntity.status(status).body(body));
    }

    /**
     * DeferredResult 完成后从等待表摘掉，避免终态事件再投递已结束的请求
     *
     * @param handle 已完成或已超时的等待
     */
    private void remove(WaitHandle handle) {
        waiters.computeIfPresent(handle.runId(), (ignored, handles) -> {
            handles.remove(handle);
            return handles.isEmpty() ? null : handles;
        });
    }

    /**
     * 读库投影，形状与 GET /runs/{id} 相同
     *
     * @param runId 已创建的 Run
     * @return 当前投影；缺失时抛 not-found
     */
    private ApiDtos.RunResponse snapshot(UUID runId) {
        // 超时线程没有登录态，不能走 ControlPlaneService.getRun 的鉴权
        Run run = platform.findRun(runId).orElseThrow(() -> new ResourceNotFoundException("run"));
        JsonNode result = platform.findRunResult(runId).map(this::parse).orElse(null);
        return RunProjection.project(run, result, json);
    }

    /**
     * 解析已持久化的 result JSON
     *
     * @param value 库中的 JSON 文本，不可为空字符串以外的非法 JSON
     * @return 解析后的节点
     */
    private JsonNode parse(String value) {
        try {
            return json.readTree(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("stored JSON is invalid", failure);
        }
    }

    /**
     * 投影状态是否已是产品终态
     *
     * @param status Run 投影里的小写状态
     * @return succeeded/failed/cancelled 为 true
     */
    private static boolean isTerminal(String status) {
        return Objects.equals("succeeded", status)
                || Objects.equals("failed", status)
                || Objects.equals("cancelled", status);
    }

    private record WaitHandle(UUID runId, DeferredResult<ResponseEntity<ApiDtos.RunResponse>> deferred) {
    }
}
