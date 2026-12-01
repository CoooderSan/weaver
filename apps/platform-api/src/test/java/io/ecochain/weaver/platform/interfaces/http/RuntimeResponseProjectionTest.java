package io.ecochain.weaver.platform.interfaces.http;

import io.ecochain.weaver.platform.domain.model.RuntimeResource;
import io.ecochain.weaver.platform.domain.model.StudioMetadata;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class RuntimeResponseProjectionTest {
    private static final UUID RUNTIME_ID = UUID.fromString("ba7ca60a-a9cf-4d2d-9411-077d2624f145");

    @Test
    void projectsVersionDependentAdmissionForEveryRuntime() {
        var response = ResourceReadController.publicRuntime(runtime(), id -> false);

        assertThat(response.deploymentAdmission()).isEqualTo("version-dependent");
    }

    private static RuntimeResource runtime() {
        Instant createdAt = Instant.parse("2026-09-24T00:00:00Z");
        return new RuntimeResource(RUNTIME_ID, "runtime", "1", URI.create("https://runtime.example"),
                List.of("baseline"), new StudioMetadata(false, null, "none", null),
                "unknown", null, createdAt);
    }
}
