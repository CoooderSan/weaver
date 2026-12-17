package io.ecochain.weaver.platform.domain.model;

import java.time.Instant;
import java.util.UUID;

/** Public read projection; never includes execution payloads or workload credentials. */
public record RunSummary(UUID id, UUID agentId, String agentName, UUID agentVersionId,
                         String version, UUID deploymentId, String deploymentName,
                         UUID deploymentRevisionId, int revision, UUID runtimeId,
                         String runtimeName, String status, String keyCallOutcome, Instant createdAt, Instant updatedAt) {}
