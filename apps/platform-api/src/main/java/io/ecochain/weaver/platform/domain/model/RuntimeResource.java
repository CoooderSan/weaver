package io.ecochain.weaver.platform.domain.model;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

public record RuntimeResource(UUID id, String name, String adapterVersion, URI endpoint,
                              List<String> capabilities, StudioMetadata studio, String health,
                              Instant lastHeartbeatAt, Instant createdAt) {
    public RuntimeResource {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(endpoint, "endpoint");
        capabilities = List.copyOf(capabilities);
        Objects.requireNonNull(studio, "studio");
    }
}
