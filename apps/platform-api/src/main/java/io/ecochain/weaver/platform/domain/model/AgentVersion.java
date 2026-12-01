package io.ecochain.weaver.platform.domain.model;

import java.net.URI;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

public record AgentVersion(
        UUID id,
        UUID agentId,
        String version,
        URI artifactUri,
        String digest,
        String manifestJson,
        Instant createdAt) {

    public AgentVersion {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(agentId, "agentId");
        requireText(version, "version");
        Objects.requireNonNull(artifactUri, "artifactUri");
        if (digest == null || !digest.matches("sha256:[a-f0-9]{64}")) {
            throw new IllegalArgumentException("digest must be a lowercase sha256 digest");
        }
        requireText(manifestJson, "manifestJson");
        Objects.requireNonNull(createdAt, "createdAt");
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }
}
