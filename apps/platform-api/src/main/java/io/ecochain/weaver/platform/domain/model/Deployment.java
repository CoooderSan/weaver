package io.ecochain.weaver.platform.domain.model;

import java.time.Instant;
import java.util.UUID;

public record Deployment(UUID id, String name, UUID activeRevisionId, Instant createdAt) {}
