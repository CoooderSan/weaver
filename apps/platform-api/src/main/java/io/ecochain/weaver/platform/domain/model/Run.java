package io.ecochain.weaver.platform.domain.model;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

public final class Run {
    private final UUID id;
    private final UUID deploymentRevisionId;
    private final UUID agentVersionId;
    private final UUID runtimeId;
    private final String inputJson;
    private final Instant createdAt;
    private RunStatus status;
    private String sessionId;
    private long stateVersion;
    private Instant updatedAt;

    public Run(UUID id, UUID deploymentRevisionId, UUID agentVersionId, UUID runtimeId,
               String inputJson, Instant now) {
        this(id, deploymentRevisionId, agentVersionId, runtimeId, inputJson,
                RunStatus.QUEUED, null, 0, now, now);
    }

    public Run(UUID id, UUID deploymentRevisionId, UUID agentVersionId, UUID runtimeId,
               String inputJson, RunStatus status, String sessionId, long stateVersion,
               Instant createdAt, Instant updatedAt) {
        this.id = Objects.requireNonNull(id, "id");
        this.deploymentRevisionId = Objects.requireNonNull(deploymentRevisionId, "deploymentRevisionId");
        this.agentVersionId = Objects.requireNonNull(agentVersionId, "agentVersionId");
        this.runtimeId = Objects.requireNonNull(runtimeId, "runtimeId");
        this.inputJson = Objects.requireNonNull(inputJson, "inputJson");
        this.status = Objects.requireNonNull(status, "status");
        this.sessionId = sessionId;
        this.stateVersion = stateVersion;
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt");
        this.updatedAt = Objects.requireNonNull(updatedAt, "updatedAt");
    }

    public void transitionTo(RunStatus target, Instant now) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(now, "now");
        if (!status.canTransitionTo(target)) {
            throw new InvalidRunTransitionException(status, target);
        }
        if (status != target) {
            status = target;
            stateVersion++;
            updatedAt = now;
        }
    }

    public void bindSession(String newSessionId, Instant now) {
        if (newSessionId == null || newSessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId must not be blank");
        }
        if (sessionId != null && !sessionId.equals(newSessionId)) {
            throw new IllegalStateException("run is already bound to another session");
        }
        if (sessionId == null) {
            sessionId = newSessionId;
            stateVersion++;
            updatedAt = Objects.requireNonNull(now, "now");
        }
    }

    public UUID id() { return id; }
    public UUID deploymentRevisionId() { return deploymentRevisionId; }
    public UUID agentVersionId() { return agentVersionId; }
    public UUID runtimeId() { return runtimeId; }
    public String inputJson() { return inputJson; }
    public RunStatus status() { return status; }
    public String sessionId() { return sessionId; }
    public long stateVersion() { return stateVersion; }
    public Instant createdAt() { return createdAt; }
    public Instant updatedAt() { return updatedAt; }
}
