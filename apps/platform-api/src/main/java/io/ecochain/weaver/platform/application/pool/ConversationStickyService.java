package io.ecochain.weaver.platform.application.pool;

import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionRequest;
import io.ecochain.weaver.platform.domain.repository.ConversationPoolStateRepository;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * conversationId → 副本 sticky：首次成功派 turn 后钉住；NotReady 允许改挂（非 rebalance 扫描）
 */
@Service
public class ConversationStickyService {
    private final ConversationPoolStateRepository states;
    private final Clock clock;

    /**
     * @param states 旁表；不可空
     * @param clock 时钟；不可空
     */
    public ConversationStickyService(ConversationPoolStateRepository states, Clock clock) {
        this.states = states;
        this.clock = clock;
    }

    /**
     * 若存在 sticky endpoint 则改写 dispatch 目标；否则原样返回
     *
     * @param request 原始 dispatch；不可空
     * @return 可能改写 endpoint 后的请求
     */
    public RuntimeExecutionRequest applySticky(RuntimeExecutionRequest request) {
        Objects.requireNonNull(request, "request");
        UUID conversationId = request.conversationId();
        if (conversationId == null) {
            return request;
        }
        var snapshot = states.getOrDefault(conversationId);
        String sticky = snapshot.stickyEndpoint();
        if (sticky == null || sticky.isBlank() || sticky.equals(request.runtimeEndpoint())) {
            return request;
        }
        return withEndpoint(request, sticky);
    }

    /**
     * 首次成功派 turn 后钉住副本
     *
     * @param conversationId 会话；可空（空则忽略）
     * @param replicaId 副本身份；可空
     * @param endpoint 副本直连；可空则保留服务 endpoint
     * @param fallbackEndpoint Service endpoint；不可空当 endpoint 空时使用
     */
    public void pinAfterAccept(UUID conversationId, String replicaId, String endpoint, String fallbackEndpoint) {
        if (conversationId == null) {
            return;
        }
        String chosen = (endpoint != null && !endpoint.isBlank()) ? endpoint : fallbackEndpoint;
        if (replicaId == null && chosen == null) {
            return;
        }
        states.pinSticky(conversationId, replicaId, chosen, Instant.now(clock));
    }

    /**
     * 副本 NotReady/消失：清 sticky，允许下一轮改挂
     *
     * @param conversationId 会话；不可空
     */
    public void clearForRebind(UUID conversationId) {
        Objects.requireNonNull(conversationId, "conversationId");
        states.clearSticky(conversationId, Instant.now(clock));
    }

    private static RuntimeExecutionRequest withEndpoint(RuntimeExecutionRequest request, String endpoint) {
        return new RuntimeExecutionRequest(
                request.runId(),
                request.deploymentRevisionId(),
                request.agentVersionId(),
                request.runtimeId(),
                request.inputJson(),
                endpoint,
                request.artifactUri(),
                request.artifactDigest(),
                request.manifestJson(),
                request.configurationJson(),
                request.runStateVersion(),
                request.fencingToken(),
                request.existingExecutionId(),
                request.bindingAuthority(),
                request.mcpServersJson(),
                request.conversationId(),
                request.agentDocumentCanonical());
    }
}
