package io.ecochain.weaver.platform.domain.repository;

import io.ecochain.weaver.platform.domain.model.AgentDefinition;
import io.ecochain.weaver.platform.domain.model.Deployment;
import io.ecochain.weaver.platform.domain.model.DeploymentRevision;
import io.ecochain.weaver.platform.domain.model.Run;
import io.ecochain.weaver.platform.domain.model.RunEvent;
import io.ecochain.weaver.platform.domain.model.RuntimeResource;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PlatformRepository {
    void insertAgent(AgentDefinition agent);
    Optional<AgentDefinition> findAgent(UUID id);
    List<AgentDefinition> listAgents();
    Optional<Run> findRun(UUID id);
    Optional<String> findRunResult(UUID id);
    void insertRuntime(RuntimeResource runtime, String studioJson, String capabilitiesJson);
    Optional<RuntimeResource> findRuntime(UUID id);
    List<RuntimeResource> listRuntimes();
    boolean heartbeat(UUID runtimeId, String adapterVersion, String health, String capabilitiesJson,
                      Instant observedAt, Instant now);
    /**
     * 创建 Deployment 与首个 Revision；可选写入 sibling mcpServers companion 行
     *
     * @param mcpServersJson 规范化 mcpServers JSON 数组；null 或 {@code []} 表示不挂 remote、不落 companion 行
     */
    Deployment createDeployment(UUID deploymentId, UUID revisionId, String name, UUID agentVersionId,
                                UUID runtimeId, String configurationJson, String mcpServersJson, Instant now);
    List<Deployment> listDeployments();
    Optional<DeploymentRevision> findActiveRevision(UUID deploymentId);
    List<RunEvent> listEvents(UUID runId, long afterCursor);
    CallbackRun lockCallbackRun(UUID runId);
    EventAppendOutcome appendEvent(RunEvent event);
    CompletionOutcome completeRun(UUID runId, String sessionId, String outcome, String resultJson,
                                  Instant completedAt, Instant now);
    boolean bindAccepted(UUID runId, String leaseOwner, long fencingToken, String sessionId, Instant now);
    /**
     * Binds the host-issued execution identity when a Runtime callback beats the
     * dispatcher's 202 response handling. Implementations must only bind an
     * unbound dispatching Run owned by the authenticated Runtime and with no
     * persisted callback evidence.
     */
    boolean bindCallbackAccepted(UUID runId, UUID runtimeId, String sessionId, Instant now);
    boolean rejectFirstDispatch(UUID runId, String leaseOwner, long fencingToken, long expectedVersion, Instant now);
    /**
     * Atomically settles a cancellation when the runtime confirms execution never started.
     *
     * <p>This is a provider-neutral seam. The current SQL implementation is retained for the
     * legacy journal compatibility adapter; Pi (and other providers) must not call this method unless
     * they persist an equivalent durable pre-execution fact. They should report
     * {@code CANCELLED_BEFORE_EXECUTION} only when that fact is available, otherwise use the
     * delivered/recovery-owned outcomes and let normal reconciliation settle the Run.</p>
     */
    boolean cancelBeforeExecution(UUID runId, long expectedVersion, Instant cancelledAt);
    void enqueueDispatch(UUID runId, Instant now);
    boolean requestCancellation(UUID runId, Instant requestedAt, String reason);

    record CallbackRun(Run run, long lastCursor) {}
    enum EventAppendOutcome { INSERTED, REPLAY, CONFLICT, NON_MONOTONIC }
    enum CompletionOutcome { COMPLETED, REPLAY, CONFLICT }
}
