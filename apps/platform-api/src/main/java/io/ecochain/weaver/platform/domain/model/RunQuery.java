package io.ecochain.weaver.platform.domain.model;

import java.time.Instant;
import java.util.UUID;

public record RunQuery(UUID runId, String status, UUID agentId, UUID deploymentId,
                       UUID runtimeId, Instant createdAfter, Instant createdBefore,
                       int limit, Position position) {
    public record Position(Instant createdAt, UUID id) {}
}
