package io.ecochain.weaver.platform.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.ecochain.weaver.platform.application.invocation.CallChainEventEnricher;
import io.ecochain.weaver.platform.application.invocation.InvocationAuthDecision;
import io.ecochain.weaver.platform.application.invocation.RunCallerEvidence;
import io.ecochain.weaver.platform.application.invocation.RunCallerEvidenceFactory;
import io.ecochain.weaver.platform.application.security.Authorizer;
import io.ecochain.weaver.platform.application.security.IdentityProvider;
import io.ecochain.weaver.platform.application.security.RuntimeAuthenticator;
import io.ecochain.weaver.platform.application.publication.ManagedArtifactGuard;
import io.ecochain.weaver.platform.application.publication.PublicationException;
import io.ecochain.weaver.platform.domain.model.AgentDefinition;
import io.ecochain.weaver.platform.domain.model.AgentVersion;
import io.ecochain.weaver.platform.domain.model.Deployment;
import io.ecochain.weaver.platform.domain.model.DeploymentRevision;
import io.ecochain.weaver.platform.domain.model.Run;
import io.ecochain.weaver.platform.domain.model.RunEvent;
import io.ecochain.weaver.platform.domain.model.RunStatus;
import io.ecochain.weaver.platform.domain.model.RuntimeResource;
import io.ecochain.weaver.platform.domain.model.StudioMetadata;
import io.ecochain.weaver.platform.domain.repository.AgentVersionRepository;
import io.ecochain.weaver.platform.domain.repository.AuditRepository;
import io.ecochain.weaver.platform.domain.repository.PlatformRepository;
import io.ecochain.weaver.platform.domain.repository.RunCallerEvidenceRepository;
import io.ecochain.weaver.platform.domain.repository.RunRepository;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

@Service
public class ControlPlaneService {
    private final PlatformRepository platform;
    private final AgentVersionRepository versions;
    private final RunRepository runs;
    private final CreateAgentVersionService createVersions;
    private final AuditRepository audits;
    private final CallbackConflictAuditor callbackConflictAuditor;
    private final RuntimeCallbackIdempotencyRepository callbackIdempotency;
    private final Authorizer authorizer;
    private final IdentityProvider identities;
    private final RuntimeAuthenticator runtimeAuthenticator;
    private final ObjectMapper json;
    private final Clock clock;
    private final Supplier<UUID> ids;
    private final io.ecochain.weaver.platform.application.admission.DeploymentAdmissions admissions;
    private final RunCallerEvidenceFactory callerEvidenceFactory;
    private final RunCallerEvidenceRepository callerEvidence;
    private final CallChainEventEnricher callChainEnricher;

    public ControlPlaneService(PlatformRepository platform, AgentVersionRepository versions,
                               RunRepository runs, CreateAgentVersionService createVersions,
                               AuditRepository audits, CallbackConflictAuditor callbackConflictAuditor,
                               RuntimeCallbackIdempotencyRepository callbackIdempotency,
                               Authorizer authorizer,
                               IdentityProvider identities, RuntimeAuthenticator runtimeAuthenticator,
                               ObjectMapper json, Clock clock, Supplier<UUID> ids,
                               io.ecochain.weaver.platform.application.admission.DeploymentAdmissions admissions,
                               RunCallerEvidenceFactory callerEvidenceFactory,
                               RunCallerEvidenceRepository callerEvidence,
                               CallChainEventEnricher callChainEnricher) {
        this.platform = platform;
        this.versions = versions;
        this.runs = runs;
        this.createVersions = createVersions;
        this.audits = audits;
        this.callbackConflictAuditor = callbackConflictAuditor;
        this.callbackIdempotency = callbackIdempotency;
        this.authorizer = authorizer;
        this.identities = identities;
        this.runtimeAuthenticator = runtimeAuthenticator;
        this.json = json;
        this.clock = clock;
        this.ids = ids;
        this.admissions = admissions;
        this.callerEvidenceFactory = callerEvidenceFactory;
        this.callerEvidence = callerEvidence;
        this.callChainEnricher = callChainEnricher;
    }

    @Transactional
    public AgentDefinition createAgent(String name, String description, String owner) {
        authorizer.require("create", "agent", "new");
        Instant now = Instant.now(clock);
        AgentDefinition agent = new AgentDefinition(ids.get(), name, description, owner, now);
        platform.insertAgent(agent);
        audit("agent.created", "agent", agent.id().toString(), now);
        return agent;
    }

    public List<AgentDefinition> listAgents() {
        authorizer.require("list", "agent", "collection");
        return platform.listAgents();
    }

    @Transactional
    public AgentVersion createAgentVersion(UUID agentId, String version, URI artifactUri,
                                           String digest, JsonNode manifest) {
        authorizer.require("create", "agent-version", agentId.toString());
        ManagedArtifactGuard.requireLegacy(artifactUri, manifest, PublicationException.Kind.PUBLICATION_REQUIRED);
        platform.findAgent(agentId).orElseThrow(() -> new ResourceNotFoundException("agent"));
        return createVersions.create(agentId, version, artifactUri, digest, stringify(manifest), actor());
    }

    public List<AgentVersion> listAgentVersions(UUID agentId) {
        authorizer.require("list", "agent-version", agentId.toString());
        platform.findAgent(agentId).orElseThrow(() -> new ResourceNotFoundException("agent"));
        return versions.listByAgentId(agentId);
    }

    @Transactional
    public RuntimeResource registerRuntime(String name, String adapterVersion, URI endpoint,
                                           List<String> capabilities, StudioMetadata studio) {
        authorizer.require("create", "runtime", "new");
        PublicRuntimeUrls.requireSafe(endpoint);
        if (studio.baseUrl() != null) PublicRuntimeUrls.requireSafe(studio.baseUrl());
        Instant now = Instant.now(clock);
        RuntimeResource runtime = new RuntimeResource(ids.get(), name, adapterVersion, endpoint,
                capabilities, studio, "unknown", null, now);
        platform.insertRuntime(runtime, stringify(json.valueToTree(studio)), stringify(json.valueToTree(capabilities)));
        audit("runtime.created", "runtime", runtime.id().toString(), now);
        return runtime;
    }

    public List<RuntimeResource> listRuntimes() {
        authorizer.require("list", "runtime", "collection");
        return platform.listRuntimes();
    }

    @Transactional
    public Deployment createDeployment(String name, UUID agentVersionId, UUID runtimeId,
                                       JsonNode configuration) {
        return createDeployment(name, agentVersionId, runtimeId, configuration, null);
    }

    /**
     * Legacy Deployment create with optional sibling mcpServers companion JSON.
     *
     * @param mcpServersJson normalized mcpServers array text; null/blank/[] = no companion row
     */
    @Transactional
    public Deployment createDeployment(String name, UUID agentVersionId, UUID runtimeId,
                                       JsonNode configuration, String mcpServersJson) {
        authorizer.require("create", "deployment", "new");
        AgentVersion selected = versions.findById(agentVersionId)
                .orElseThrow(() -> new ResourceNotFoundException("agent version"));
        ManagedArtifactGuard.requireLegacy(selected.artifactUri(), parse(selected.manifestJson()),
                PublicationException.Kind.ADMISSION_REQUIRED);
        platform.findRuntime(runtimeId).orElseThrow(() -> new ResourceNotFoundException("runtime"));
        Instant now = Instant.now(clock);
        Deployment deployment = platform.createDeployment(ids.get(), ids.get(), name, agentVersionId,
                runtimeId, stringify(configuration), mcpServersJson, now);
        audit("deployment.created", "deployment", deployment.id().toString(), now);
        return deployment;
    }

    public List<Deployment> listDeployments() {
        authorizer.require("list", "deployment", "collection");
        return platform.listDeployments();
    }

    /**
     * UUID 入口创建 Run；调用方按 by-id + 当时绑定的 invocation key 记录
     *
     * @param deploymentId   Deployment ID
     * @param input          Run 输入
     * @param idempotencyKey 幂等键
     * @return 新建或重放结果
     */
    @Transactional
    public RunRepository.CreationResult createRun(UUID deploymentId, JsonNode input, String idempotencyKey) {
        return createRun(deploymentId, input, idempotencyKey,
                callerEvidenceFactory.forById(deploymentId, actor()));
    }

    /**
     * 创建 Run，并把非密调用方身份写入同一条调用链证据
     *
     * @param deploymentId   Deployment ID
     * @param input          Run 输入
     * @param idempotencyKey 幂等键
     * @param caller         创建时的调用方快照；不可空
     * @return 新建或重放结果
     */
    @Transactional
    public RunRepository.CreationResult createRun(UUID deploymentId, JsonNode input, String idempotencyKey,
                                                   RunCallerEvidence caller) {
        return createRun(deploymentId, input, idempotencyKey, caller, null);
    }

    /**
     * 外部允许调用：按已验证 invoker 隔离幂等，并写入当时授权快照
     *
     * @param deploymentId   Deployment ID
     * @param input          Run 输入
     * @param idempotencyKey 幂等键
     * @param caller         非密调用方快照；不可空
     * @param decision       允许决定；外部调用不可空，内部会话传 null
     * @return 新建或重放结果
     */
    @Transactional
    public RunRepository.CreationResult createRun(UUID deploymentId, JsonNode input, String idempotencyKey,
                                                   RunCallerEvidence caller, InvocationAuthDecision decision) {
        authorizer.require("create", "run", "new");
        String scope = allowIdempotencyScope(caller);
        var replay = admissions.replayRun(deploymentId, stringify(input), scope, idempotencyKey);
        if (replay.isPresent()) return new RunRepository.CreationResult(
                runs.findById(replay.get()).orElseThrow(() -> new ResourceNotFoundException("run")), false);
        UUID selectedRevision = admissions.selectForRun(deploymentId);
        DeploymentRevision revision = platform.findActiveRevision(deploymentId)
                .orElseThrow(() -> new ResourceNotFoundException("deployment"));
        if (!revision.id().equals(selectedRevision)) throw new IllegalStateException("selected revision changed while locked");
        Instant now = Instant.now(clock);
        Run run = new Run(ids.get(), revision.id(), revision.agentVersionId(), revision.runtimeId(),
                stringify(input), now);
        RunRepository.CreationResult result = runs.createIdempotently(run, scope, idempotencyKey);
        if (result.created()) {
            // 调用方身份与当时授权判断同事务落库，随后合并进 run.started；不写入业务 MCP 鉴权
            String evidenceJson = callerEvidenceFactory.toJson(caller, decision);
            callerEvidence.insert(result.run().id(), evidenceJson, now);
            platform.enqueueDispatch(result.run().id(), now);
            audits.append(ids.get(), auditActor(), "run.created", "run", result.run().id().toString(),
                    evidenceJson, now);
        }
        return result;
    }

    /**
     * 外部调用 Deployment 被凭证拦截时仍落一条 FAILED 调用链，不派发宿主。
     * 幂等作用域与成功创建分开，避免 401/403 占用随后带凭证重试的同一 Idempotency-Key。
     *
     * @param deploymentId   目标 Deployment；不可空
     * @param input          请求 input；可空
     * @param idempotencyKey 客户端幂等键；不可空
     * @param caller         当时能确定的非密身份；不可空
     * @param decision       拒绝决定；必须是 deny
     * @return 拒绝记录对应的 Run（新建或同键重放）
     */
    @Transactional
    public Run recordDeniedInvocation(UUID deploymentId, JsonNode input, String idempotencyKey,
            RunCallerEvidence caller, InvocationAuthDecision decision) {
        if (decision == null || decision.allowed()) {
            throw new IllegalArgumentException("denied invocation requires a deny decision");
        }
        // 拒绝落链不是管理动作，匿名缺失凭证也必须能记；不走 selectForRun
        String denyScope = denyIdempotencyScope(decision);
        var replay = admissions.replayRun(deploymentId, stringify(input), denyScope, idempotencyKey);
        if (replay.isPresent()) {
            return runs.findById(replay.get()).orElseThrow(() -> new ResourceNotFoundException("run"));
        }
        var revision = admissions.lockRevisionForDeniedAudit(deploymentId);
        Instant now = Instant.now(clock);
        UUID runId = ids.get();
        String sessionId = "weaver-denied-" + runId;
        Run run = new Run(runId, revision.revisionId(), revision.agentVersionId(), revision.runtimeId(),
                stringify(input), RunStatus.FAILED, sessionId, 0, now, now);
        RunRepository.CreationResult result = runs.createIdempotently(run, denyScope, idempotencyKey);
        if (result.created()) {
            String evidenceJson = callerEvidenceFactory.toJson(caller, decision);
            callerEvidence.insert(result.run().id(), evidenceJson, now);
            appendDeniedCallChain(result.run(), caller, decision, now);
            audits.append(ids.get(), auditActor(), "invocation.authorization.denied", "run",
                    result.run().id().toString(), evidenceJson, now);
        }
        return result.run();
    }

    /**
     * 在拒绝 Run 上写入 run.started 与 invocation.authorization.denied，同 session、不含密钥。
     *
     * @param run      已落库的 FAILED Run
     * @param caller   非密调用方
     * @param decision 拒绝决定
     * @param now      事件时间
     */
    private void appendDeniedCallChain(Run run, RunCallerEvidence caller, InvocationAuthDecision decision,
            Instant now) {
        ObjectNode started = json.createObjectNode();
        started.put("status", "failed");
        started.put("admission", "denied");
        started.set("authorizationScope", invocationScope(caller, decision));
        RunEvent startedEvent = callChainEnricher.enrich(run.id(),
                new RunEvent(run.id(), run.sessionId(), 0, "run.started", now, started.toString()));
        requireInserted(platform.appendEvent(startedEvent));
        ObjectNode denied = json.createObjectNode();
        denied.put("schemaVersion", "weaver.invocation-authorization.v1");
        denied.put("decision", "deny");
        ObjectNode matched = denied.putObject("matched");
        matched.put("reason", decision.reason());
        matched.put("targetDeploymentId", caller.deploymentId().toString());
        matched.put("entry", caller.entry());
        requireInserted(platform.appendEvent(new RunEvent(run.id(), run.sessionId(), 1,
                "invocation.authorization.denied", now, denied.toString())));
    }

    /**
     * 拒绝当时的授权范围：目标 Deployment 与该凭证已绑定的 Deployment 列表。
     *
     * @param caller   非密身份
     * @param decision 拒绝决定
     * @return 不含密钥的 authorizationScope
     */
    private ObjectNode invocationScope(RunCallerEvidence caller, InvocationAuthDecision decision) {
        ObjectNode scope = json.createObjectNode();
        scope.put("schemaVersion", "weaver.invocation-authorization-scope.v1");
        scope.put("targetDeploymentId", caller.deploymentId().toString());
        scope.put("reason", decision.reason());
        ArrayNode bound = scope.putArray("boundDeploymentIds");
        if (decision.invoker() != null) {
            for (UUID deploymentId : decision.invoker().deploymentIds()) {
                bound.add(deploymentId.toString());
            }
        }
        return scope;
    }

    /**
     * 平台自写事件必须实际插入；重放/冲突表示拒绝链未按预期落库。
     *
     * @param outcome append 结果；不可空
     */
    private void requireInserted(PlatformRepository.EventAppendOutcome outcome) {
        if (outcome != PlatformRepository.EventAppendOutcome.INSERTED) {
            throw new IllegalStateException("denied invocation events were not inserted: " + outcome);
        }
    }

    public Run getRun(UUID runId) {
        authorizer.require("read", "run", runId.toString());
        Run run = platform.findRun(runId).orElseThrow(() -> new ResourceNotFoundException("run"));
        assertInvokerMayRead(runId);
        return run;
    }

    public RunDetail getRunDetail(UUID runId) {
        Run run = getRun(runId);
        return new RunDetail(run, getRunResult(runId), callerEvidence.findInvocation(runId).orElse(null));
    }

    public record RunDetail(Run run, JsonNode result, RunCallerEvidenceRepository.Invocation invocation) {}

    public JsonNode getRunResult(UUID runId) {
        return platform.findRunResult(runId).map(this::parse).orElse(null);
    }

    public List<RunEvent> listEvents(UUID runId, long afterCursor) {
        getRun(runId);
        return platform.listEvents(runId, afterCursor);
    }

    @Transactional
    public void cancelRun(UUID runId, Instant requestedAt, String reason) {
        authorizer.require("cancel", "run", runId.toString());
        Run run = platform.findRun(runId).orElseThrow(() -> new ResourceNotFoundException("run"));
        if (!run.status().isTerminal() && platform.requestCancellation(runId, requestedAt, reason)) {
            audit("run.cancellation-requested", "run", runId.toString(), requestedAt);
        }
    }

    public RuntimeResource runtimeForRun(UUID runId) {
        Run run = getRun(runId);
        return platform.findRuntime(run.runtimeId()).orElseThrow(() -> new ResourceNotFoundException("runtime"));
    }

    @Transactional
    public void heartbeat(UUID runtimeId, String adapterVersion, String health,
                          List<String> capabilities, Instant observedAt) {
        runtimeAuthenticator.requireRuntime(runtimeId);
        if (!platform.heartbeat(runtimeId, adapterVersion, health,
                stringify(json.valueToTree(capabilities)), observedAt, Instant.now(clock))) {
            throw new ResourceNotFoundException("runtime");
        }
    }

    @Transactional
    public void appendEvents(UUID runId, List<RunEvent> events,
                             String idempotencyKey, String requestHash) {
        Run run = authenticateCallback(runId);
        if (callbackReplay(runId, "events", idempotencyKey, requestHash)) return;
        PlatformRepository.CallbackRun locked = platform.lockCallbackRun(runId);
        if (locked == null) throw new ResourceNotFoundException("run");
        if (run.sessionId() == null && !events.isEmpty()) {
            String callbackSession = events.getFirst().sessionId();
            if (callbackSession == null || callbackSession.isBlank()) {
                callbackConflict(runId, "callback session identity is missing");
            }
            for (RunEvent event : events) {
                if (!event.runId().equals(runId) || !event.sessionId().equals(callbackSession)) {
                    callbackConflict(runId, "callback identity does not match the Run");
                }
            }
            platform.bindCallbackAccepted(runId, run.runtimeId(), callbackSession, Instant.now(clock));
            run = platform.findRun(runId).orElseThrow(() -> new ResourceNotFoundException("run"));
        }
        for (RunEvent event : events) {
            if (!event.runId().equals(runId) || !event.sessionId().equals(run.sessionId())) {
                callbackConflict(runId, "callback identity does not match the Run");
            }
            // 把创建时的调用方身份并进 run.started，与授权范围/工具动作同链可见
            RunEvent toStore = callChainEnricher.enrich(runId, event);
            PlatformRepository.EventAppendOutcome outcome = platform.appendEvent(toStore);
            if (outcome == PlatformRepository.EventAppendOutcome.CONFLICT
                    || outcome == PlatformRepository.EventAppendOutcome.NON_MONOTONIC) {
                callbackConflict(runId, "event cursor was reused or delivered out of order");
            }
        }
    }

    @Transactional
    public void completeRun(UUID runId, String sessionId, String outcome,
                            JsonNode result, Instant completedAt,
                            String idempotencyKey, String requestHash) {
        Run run = authenticateCallback(runId);
        if (callbackReplay(runId, "result", idempotencyKey, requestHash)) return;
        if (run.sessionId() == null) {
            if (sessionId == null || sessionId.isBlank()) {
                callbackConflict(runId, "callback session identity is missing");
            }
            platform.bindCallbackAccepted(runId, run.runtimeId(), sessionId, Instant.now(clock));
        }
        PlatformRepository.CompletionOutcome completion = platform.completeRun(runId, sessionId,
                outcome, stringify(result), completedAt, Instant.now(clock));
        if (completion == PlatformRepository.CompletionOutcome.CONFLICT) {
            callbackConflict(runId, "terminal callback conflicts with persisted Run state");
        }
    }

    private Run authenticateCallback(UUID runId) {
        Run run = platform.findRun(runId).orElseThrow(() -> new ResourceNotFoundException("run"));
        runtimeAuthenticator.requireRuntime(run.runtimeId());
        return run;
    }

    private boolean callbackReplay(UUID runId, String operation, String idempotencyKey, String requestHash) {
        if (idempotencyKey == null && requestHash == null) return false;
        if (idempotencyKey == null || requestHash == null) {
            throw new IllegalArgumentException("callback idempotency identity is incomplete");
        }
        var claim = callbackIdempotency.claim(runId, operation, idempotencyKey, requestHash);
        if (claim == RuntimeCallbackIdempotencyRepository.Claim.CONFLICT) {
            callbackConflict(runId, "callback idempotency key was reused with different content");
        }
        return claim == RuntimeCallbackIdempotencyRepository.Claim.REPLAY;
    }

    private void callbackConflict(UUID runId, String message) {
        callbackConflictAuditor.record(actor(), runId);
        throw new CallbackConflictException(runId, message);
    }

    private void audit(String action, String resourceType, String resourceId, Instant now) {
        audits.append(ids.get(), actor(), action, resourceType, resourceId, "{}", now);
    }

    /**
     * 允许路径的幂等作用域：已验证调用方按 invokerId 隔离；内部会话仍用平台主体
     *
     * @param caller 非密快照；不可空
     * @return 作用域
     */
    private String allowIdempotencyScope(RunCallerEvidence caller) {
        if (caller.invokerId() != null) {
            return "invoker:" + caller.invokerId();
        }
        return "principal:" + actor();
    }

    /**
     * 拒绝路径按已验证调用方隔离；缺失/无效不信任客户端声称的身份
     *
     * @param decision 拒绝决定；不可空
     * @return 作用域
     */
    private String denyIdempotencyScope(InvocationAuthDecision decision) {
        if (decision.invoker() != null) {
            return "invoker:" + decision.invoker().id() + ":invocation-denied";
        }
        return "invoker:anonymous:" + decision.reason() + ":invocation-denied";
    }

    /**
     * 调用方凭证主体只能读自己落链的 Run，避免枚举别人的事件
     *
     * @param runId Run
     */
    private void assertInvokerMayRead(UUID runId) {
        var identity = identities.currentIdentity();
        if (!identity.roles().contains("ROLE_INVOKER") || identity.roles().contains("ROLE_PLATFORM_USER")) {
            return;
        }
        String subject = identity.subject();
        String prefix = "invoker:";
        if (!subject.startsWith(prefix)) {
            throw new ResourceNotFoundException("run");
        }
        String expected = subject.substring(prefix.length());
        String raw = callerEvidence.find(runId).orElseThrow(() -> new ResourceNotFoundException("run"));
        try {
            String actual = json.readTree(raw).path("invokerId").asText("");
            if (!expected.equals(actual)) {
                throw new ResourceNotFoundException("run");
            }
        } catch (JsonProcessingException failure) {
            throw new ResourceNotFoundException("run");
        }
    }

    /**
     * 审计主体；匿名拒绝落链不能调用 currentIdentity
     *
     * @return 非密主体
     */
    private String auditActor() {
        try {
            return actor();
        } catch (AccessDeniedException missing) {
            return "invoker:anonymous";
        }
    }

    private String actor() { return identities.currentIdentity().subject(); }

    private String stringify(JsonNode node) {
        try { return json.writeValueAsString(node); }
        catch (JsonProcessingException failure) { throw new IllegalArgumentException("invalid JSON", failure); }
    }

    private JsonNode parse(String value) {
        try { return json.readTree(value); }
        catch (JsonProcessingException failure) { throw new IllegalStateException("stored JSON is invalid", failure); }
    }
}
