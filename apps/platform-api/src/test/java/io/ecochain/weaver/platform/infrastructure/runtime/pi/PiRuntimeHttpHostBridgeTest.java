package io.ecochain.weaver.platform.infrastructure.runtime.pi;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.ecochain.weaver.platform.application.runtime.RuntimeBindingAuthority;
import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionRequest;
import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryPort;
import io.ecochain.weaver.platform.domain.model.RuntimeReadiness;
import io.ecochain.weaver.platform.domain.model.RuntimeReadinessDigests;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class PiRuntimeHttpHostBridgeTest {
    private static final Instant NOW = Instant.parse("2026-09-29T04:00:00Z");
    private static final String DIGEST = "sha256:" + "0".repeat(64);
    private final ObjectMapper json = new ObjectMapper();
    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    @Test
    void bindsExecutionReadinessAndRecoveryToOneFixedProviderNeutralHost() throws Exception {
        UUID runtimeId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        RuntimeReadiness.Receipt receipt = receipt(runtimeId);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/health", exchange -> respond(exchange, 200, Map.of(
                "status", "ready",
                "readinessReceipt", Map.of(
                        "schemaVersion", RuntimeReadinessDigests.RECEIPT_SCHEMA,
                        "challengeDigest", receipt.challenge().challengeDigest(),
                        "receiptDigest", receipt.receiptDigest()))));
        server.createContext("/runtime/v1/runs", exchange -> respond(exchange, 202, Map.of(
                "runId", runId.toString(), "executionId", "pi-execution-1")));
        server.createContext("/runtime/v1/recovery/candidates", exchange -> respond(exchange, 200, Map.of(
                "schemaVersion", "weaver.runtime-recovery-candidates.v1", "runIds", java.util.List.of(runId))));
        server.createContext("/runtime/v1/runs/" + runId + "/recovery", exchange -> respond(exchange, 200, Map.of(
                "schemaVersion", "weaver.runtime-recovery.v1",
                "runId", runId.toString(),
                "executionId", "pi-execution-1",
                "executionAccepted", true,
                "terminalSignal", "AMBIGUOUS",
                "observedAt", NOW.toString(),
                "evidenceDigest", DIGEST,
                "uncertaintyReason", "execution-boundary-uncertain",
                "observedCursor", 2,
                "stateVersion", 1)));
        server.start();

        URI endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        var registrations = PiRuntimeHttpHostBridge.register(
                json, runtimeId::equals, () -> receipt, receipt::challenge, runtimeId,
                endpoint, URI.create("https://platform.example/callbacks"), "platform-only",
                Clock.fixed(NOW, ZoneOffset.UTC), Duration.ofMinutes(1), Duration.ofSeconds(1),
                Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(1));

        var execution = new PiRuntimeExecutionPort(registrations.execution());
        assertThat(execution.claimsRuntime(runtimeId)).isTrue();
        assertThat(execution.dispatch(request(runId, runtimeId)).executionId()).isEqualTo("pi-execution-1");

        RuntimeRecoveryPort recovery = registrations.recovery().requireHostOwnedRecovery();
        assertThat(recovery.recoveryCandidates(1)).containsExactly(runId);
        RuntimeRecoveryPort.RecoveryResult observation = recovery.recover(runId);
        assertThat(observation.runtimeId()).isEqualTo(runtimeId);
        assertThat(observation.terminalSignal()).isEqualTo(RuntimeRecoveryPort.TerminalSignal.AMBIGUOUS);
        assertThat(observation.observedCursor()).isEqualTo(2);
        assertThat(observation.stateVersion()).isEqualTo(1);
    }

    private static RuntimeExecutionRequest request(UUID runId, UUID runtimeId) {
        return new RuntimeExecutionRequest(runId, UUID.randomUUID(), UUID.randomUUID(), runtimeId,
                "{\"prompt\":\"hello\"}", "https://ignored.invalid", "oci://agent/pi:1", DIGEST,
                "{}", "{}", 0, 1, null, RuntimeBindingAuthority.DURABLE_EXECUTION_PORT);
    }

    private static RuntimeReadiness.Receipt receipt(UUID runtimeId) {
        Instant challengedAt = NOW.minusSeconds(10);
        UUID challengeId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        UUID incarnationId = UUID.randomUUID();
        String release = RuntimeReadinessDigests.sha256("release");
        String composition = RuntimeReadinessDigests.sha256("composition");
        String bindings = RuntimeReadinessDigests.sha256("bindings");
        String config = RuntimeReadinessDigests.sha256("config");
        String challengeDigest = RuntimeReadinessDigests.challenge(challengeId, runtimeId, jobId,
                RuntimeReadiness.Phase.LIVE_ACTIVATION, "pi-host-1", release, composition, bindings,
                incarnationId, config, 3, challengedAt);
        var challenge = new RuntimeReadiness.Challenge(challengeId, runtimeId, jobId,
                RuntimeReadiness.Phase.LIVE_ACTIVATION, "pi-host-1", release, composition, bindings,
                incarnationId, config, 3, challengeDigest, challengedAt);
        String evidence = RuntimeReadinessDigests.sha256("host-evidence");
        String receiptDigest = RuntimeReadinessDigests.receipt(challengeDigest,
                RuntimeReadiness.Outcome.READY, "host-ready", evidence);
        return new RuntimeReadiness.Receipt(RuntimeReadinessDigests.RECEIPT_SCHEMA, challenge,
                RuntimeReadiness.Outcome.READY, "host-ready", evidence, receiptDigest, NOW.minusSeconds(5));
    }

    private void respond(com.sun.net.httpserver.HttpExchange exchange, int status, Object value) throws java.io.IOException {
        byte[] bytes = json.writeValueAsString(value).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
