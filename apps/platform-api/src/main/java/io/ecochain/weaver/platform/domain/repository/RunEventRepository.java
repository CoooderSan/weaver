package io.ecochain.weaver.platform.domain.repository;

import java.time.Instant;
import java.util.UUID;

public interface RunEventRepository {
    boolean appendIfNew(UUID runId, String sessionId, long cursor, String eventType,
                        String payloadJson, Instant occurredAt);
}
