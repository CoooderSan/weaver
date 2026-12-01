package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.application.invocation.RunBecameTerminal;
import io.ecochain.weaver.platform.application.invocation.WaitSeconds;
import io.ecochain.weaver.platform.domain.model.Run;
import io.ecochain.weaver.platform.domain.model.RunStatus;
import io.ecochain.weaver.platform.domain.repository.PlatformRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;
import org.springframework.web.context.request.async.DeferredResult;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/** 终态事件收口等待；已终态则不必进入异步空等 */
@ExtendWith(MockitoExtension.class)
class RunWaitServiceTest {
    private static final Instant NOW = Instant.parse("2026-11-03T00:00:00Z");
    private final ObjectMapper json = new ObjectMapper();
    @Mock PlatformRepository platform;

    /** 重放已终态 Run 时不应再挂起请求 */
    @Test
    void alreadyTerminalCompletesImmediatelyWithOk() {
        UUID runId = UUID.randomUUID();
        when(platform.findRun(runId)).thenReturn(Optional.of(run(runId, RunStatus.SUCCEEDED)));
        when(platform.findRunResult(runId)).thenReturn(Optional.empty());
        RunWaitService waits = new RunWaitService(platform, json);

        DeferredResult<ResponseEntity<ApiDtos.RunResponse>> deferred = waits.await(runId, WaitSeconds.of(5));

        assertThat(deferred.hasResult()).isTrue();
        ResponseEntity<ApiDtos.RunResponse> response = result(deferred);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody().status()).isEqualTo("succeeded");
    }

    /** 等待期间收到终态事件则 200 返回当前投影 */
    @Test
    void terminalEventCompletesQueuedWaitWithOk() {
        UUID runId = UUID.randomUUID();
        Run live = run(runId, RunStatus.QUEUED);
        when(platform.findRun(runId)).thenReturn(Optional.of(live));
        when(platform.findRunResult(runId)).thenReturn(Optional.empty());
        RunWaitService waits = new RunWaitService(platform, json);
        DeferredResult<ResponseEntity<ApiDtos.RunResponse>> deferred = waits.await(runId, WaitSeconds.of(5));
        assertThat(deferred.hasResult()).isFalse();

        when(platform.findRun(runId)).thenReturn(Optional.of(run(runId, RunStatus.FAILED)));
        waits.onTerminal(new RunBecameTerminal(runId));

        ResponseEntity<ApiDtos.RunResponse> response = result(deferred);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody().status()).isEqualTo("failed");
    }

    /** MockMvc 不会自动触发 DeferredResult 超时，用 expire 锁住 202 语义 */
    @Test
    void timeoutWhileQueuedReturnsAcceptedWithRunId() {
        UUID runId = UUID.randomUUID();
        when(platform.findRun(runId)).thenReturn(Optional.of(run(runId, RunStatus.QUEUED)));
        when(platform.findRunResult(runId)).thenReturn(Optional.empty());
        RunWaitService waits = new RunWaitService(platform, json);
        DeferredResult<ResponseEntity<ApiDtos.RunResponse>> deferred = waits.await(runId, WaitSeconds.of(5));
        assertThat(deferred.hasResult()).isFalse();

        waits.expire(runId);

        ResponseEntity<ApiDtos.RunResponse> response = result(deferred);
        assertThat(response.getStatusCode().value()).isEqualTo(202);
        assertThat(response.getBody().id()).isEqualTo(runId);
        assertThat(response.getBody().status()).isEqualTo("queued");
    }

    /**
     * 取出已经 setResult 的 HTTP 响应
     *
     * @param deferred 等待句柄
     * @return 非空响应；测试里只在 hasResult 之后调用
     */
    @SuppressWarnings("unchecked")
    private static ResponseEntity<ApiDtos.RunResponse> result(
            DeferredResult<ResponseEntity<ApiDtos.RunResponse>> deferred) {
        return (ResponseEntity<ApiDtos.RunResponse>) deferred.getResult();
    }

    private static Run run(UUID id, RunStatus status) {
        return new Run(id, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "{}", status, null, 0, NOW, NOW);
    }
}
