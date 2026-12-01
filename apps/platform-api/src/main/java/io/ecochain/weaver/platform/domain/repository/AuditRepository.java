package io.ecochain.weaver.platform.domain.repository;

import java.time.Instant;
import java.util.UUID;

public interface AuditRepository {
    void append(UUID id, String actor, String action, String resourceType,
                String resourceId, String detailsJson, Instant occurredAt);
}
