package io.ecochain.weaver.platform.domain.model;

import java.time.Instant;
import java.util.UUID;

public record RunEvent(UUID runId, String sessionId, long cursor, String type,
                       Instant occurredAt, String payloadJson) {}
