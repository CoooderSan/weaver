package io.ecochain.weaver.platform.domain.model;

import java.time.Instant;
import java.util.UUID;

public record DeploymentRevision(UUID id, UUID deploymentId, int revision, UUID agentVersionId,
                                 UUID runtimeId, String configurationJson, Instant createdAt) {}
