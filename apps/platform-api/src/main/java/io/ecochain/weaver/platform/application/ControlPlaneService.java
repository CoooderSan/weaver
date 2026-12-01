package io.ecochain.weaver.platform.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import io.ecochain.weaver.platform.domain.model.RuntimeResource;
import io.ecochain.weaver.platform.domain.model.StudioMetadata;
import io.ecochain.weaver.platform.domain.repository.AgentVersionRepository;
import io.ecochain.weaver.platform.domain.repository.AuditRepository;
import io.ecochain.weaver.platform.domain.repository.PlatformRepository;
import io.ecochain.weaver.platform.domain.repository.RunRepository;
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

    public ControlPlaneService(PlatformRepository platform, AgentVersionRepository versions,
                               RunRepository runs, CreateAgentVersionService createVersions,
                               AuditRepository audits, CallbackConflictAuditor callbackConflictAuditor,
                               RuntimeCallbackIdempotencyRepository callbackIdempotency,
                               Authorizer authorizer,
                               IdentityProvider identities, RuntimeAuthenticator runtimeAuthenticator,
                               ObjectMapper json, Clock clock, Supplier<UUID> ids,
                               io.ecochain.weaver.platform.application.admission.DeploymentAdmissions admissions) {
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

    @Transactional
    public RunRepository.CreationResult createRun(UUID deploymentId, JsonNode input, String idempotencyKey) {
        authorizer.require("create", "run", "new");
        String subject = actor();
        var replay = admissions.replayRun(deploymentId, stringify(input), "principal:" + subject, idempotencyKey);
        if (replay.isPresent()) return new RunRepository.CreationResult(
                runs.findById(replay.get()).orElseThrow(() -> new ResourceNotFoundException("run")), false);
        UUID selectedRevision = admissions.selectForRun(deploymentId);
        DeploymentRevision revision = platform.findActiveRevision(deploymentId)
                .orElseThrow(() -> new ResourceNotFoundException("deployment"));
        if (!revision.id().equals(selectedRevision)) throw new IllegalStateException("selected revision changed while locked");
        Instant now = Instant.now(clock);
        Run run = new Run(ids.get(), revision.id(), revision.agentVersionId(), revision.runtimeId(),
                stringify(input), now);
        RunRepository.CreationResult result = runs.createIdempotently(
                run, "principal:" + subject, idempotencyKey);
        if (result.created()) {
            platform.enqueueDispatch(result.run().id(), now);
            audit("run.created", "run", result.run().id().toString(), now);
        }
        return result;
    }

    public Run getRun(UUID runId) {
        authorizer.require("read", "run", runId.toString());
        return platform.findRun(runId).orElseThrow(() -> new ResourceNotFoundException("run"));
    }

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
            PlatformRepository.EventAppendOutcome outcome = platform.appendEvent(event);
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
