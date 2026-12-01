package io.ecochain.weaver.platform.infrastructure.runtime;

import io.ecochain.weaver.platform.application.runtime.RuntimeBindingAuthority;
import io.ecochain.weaver.platform.application.runtime.RuntimeCancellationRequest;
import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionRequest;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RuntimeExecutionRequestValidationTest {
    @Test
    void directlyConstructsGatewayRequestFixture() {
        RuntimeExecutionRequest request = request(RuntimeBindingAuthority.GATEWAY);

        assertThat(request.bindingAuthority()).isEqualTo(RuntimeBindingAuthority.GATEWAY);
        assertThat(request.runStateVersion()).isEqualTo(3);
        assertThat(request.fencingToken()).isEqualTo(7);
    }

    @Test
    void directlyConstructsDurableExecutionPortFixture() {
        RuntimeExecutionRequest request = request(RuntimeBindingAuthority.DURABLE_EXECUTION_PORT);
        RuntimeCancellationRequest cancellation = new RuntimeCancellationRequest(
                request, Instant.parse("2026-09-05T00:01:00Z"), "operator request");

        assertThat(cancellation.execution()).isSameAs(request);
        assertThat(cancellation.reason()).isEqualTo("operator request");
    }

    @Test
    void rejectsInvalidExecutionIdentity() {
        RuntimeExecutionRequest base = request(RuntimeBindingAuthority.GATEWAY);

        assertThatThrownBy(() -> new RuntimeExecutionRequest(base.runId(), base.deploymentRevisionId(),
                base.agentVersionId(), base.runtimeId(), base.inputJson(), base.runtimeEndpoint(),
                base.artifactUri(), base.artifactDigest(), base.manifestJson(), base.configurationJson(),
                base.runStateVersion(), base.fencingToken(), "session\nforged", base.bindingAuthority()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("bounded printable");
    }

    private static RuntimeExecutionRequest request(RuntimeBindingAuthority authority) {
        return new RuntimeExecutionRequest(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), "{\"count\":1}", "http://runtime.example", "oci://agent:1",
                "sha256:" + "a".repeat(64), "{}", "{}", 3, 7, "existing-execution", authority);
    }
}
