package io.ecochain.weaver.platform.domain.model;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AgentVersionTest {
    @Test
    void requiresContentAddressedArtifactDigest() {
        assertThatThrownBy(() -> new AgentVersion(UUID.randomUUID(), UUID.randomUUID(), "1.0.0",
                URI.create("oci://registry/agent:1.0.0"), "latest", "{}", Instant.now()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sha256");
    }
}
