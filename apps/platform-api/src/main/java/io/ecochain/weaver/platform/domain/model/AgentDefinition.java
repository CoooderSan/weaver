package io.ecochain.weaver.platform.domain.model;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

public record AgentDefinition(UUID id, String name, String description, String owner, Instant createdAt) {
    public AgentDefinition {
        Objects.requireNonNull(id, "id");
        requireText(name, "name");
        description = description == null ? "" : description;
        requireText(owner, "owner");
        Objects.requireNonNull(createdAt, "createdAt");
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " must not be blank");
    }
}
