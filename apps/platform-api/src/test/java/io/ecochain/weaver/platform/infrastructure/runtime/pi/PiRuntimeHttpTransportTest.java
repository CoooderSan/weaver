package io.ecochain.weaver.platform.infrastructure.runtime.pi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.ecochain.weaver.platform.application.publication.PublicationFixtures;
import io.ecochain.weaver.platform.application.runtime.RuntimeBindingAuthority;
import io.ecochain.weaver.platform.application.runtime.RuntimeCancellationRequest;
import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionRequest;
import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionStrategy;
import io.ecochain.weaver.platform.infrastructure.runtime.RoutingRuntimeExecutionStrategy;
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
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PiRuntimeHttpTransportTest {
    private static final Instant NOW = Instant.parse("2026-09-29T02:00:00Z");
    private final ObjectMapper json = new ObjectMapper();
    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    @Test
    void composesAttestedReadinessDispatchAndCancellationOverOneFixedHost() throws Exception {
        UUID runtimeId = UUID.randomUUID();
        RuntimeReadiness.Receipt receipt = receipt(runtimeId);
        AtomicReference<JsonNode> submission = new AtomicReference<>();
        AtomicReference<JsonNode> cancellation = new AtomicReference<>();
        AtomicReference<String> authorization = new AtomicReference<>();
        AtomicReference<String> submitChallenge = new AtomicReference<>();
        AtomicReference<String> submitReceipt = new AtomicReference<>();
        AtomicReference<String> cancelChallenge = new AtomicReference<>();
        AtomicReference<String> cancelReceipt = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/health", exchange -> respond(exchange, 200, Map.of(
                "status", "ready",
                "readinessReceipt", Map.of(
                        "schemaVersion", RuntimeReadinessDigests.RECEIPT_SCHEMA,
                        "challengeDigest", receipt.challenge().challengeDigest(),
                        "receiptDigest", receipt.receiptDigest()))));
        server.createContext("/runtime/v1/runs", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            submitChallenge.set(exchange.getRequestHeaders().getFirst("X-Weaver-Readiness-Challenge-Digest"));
            submitReceipt.set(exchange.getRequestHeaders().getFirst("X-Weaver-Readiness-Receipt-Digest"));
            submission.set(json.readTree(exchange.getRequestBody()));
            respond(exchange, 202, Map.of(
                    "runId", submission.get().path("runId").asText(),
                    "sessionId", "pi-host-execution-1",
                    "acceptedAt", NOW.toString()));
        });
        server.createContext("/runtime/v1/runs/", exchange -> {
            cancelChallenge.set(exchange.getRequestHeaders().getFirst("X-Weaver-Readiness-Challenge-Digest"));
            cancelReceipt.set(exchange.getRequestHeaders().getFirst("X-Weaver-Readiness-Receipt-Digest"));
            cancellation.set(json.readTree(exchange.getRequestBody()));
            exchange.sendResponseHeaders(202, -1);
            exchange.close();
        });
        server.start();

        PiRuntimeHttpTransport transport = transport();
        PiRuntimeExecutionPort port = new PiRuntimeExecutionPort(PiRuntimeGatewayProvider.httpHostRegistration(
                runtimeId::equals, transport, () -> receipt, receipt::challenge, runtimeId,
                Clock.fixed(NOW, ZoneOffset.UTC), Duration.ofMinutes(1),
                Duration.ofSeconds(2), Duration.ofSeconds(2)));
        RuntimeExecutionRequest request = request(runtimeId);
        Instant cancelledAt = NOW.plusSeconds(1);

        assertThat(port.claimsRuntime(runtimeId)).isTrue();
        assertThat(port.dispatch(request).executionId()).isEqualTo("pi-host-execution-1");
        port.cancel(new RuntimeCancellationRequest(request, cancelledAt, "operator"));

        assertThat(authorization.get()).isEqualTo("Bearer platform-only");
        assertThat(submitChallenge.get()).isEqualTo(receipt.challenge().challengeDigest());
        assertThat(submitReceipt.get()).isEqualTo(receipt.receiptDigest());
        assertThat(cancelChallenge.get()).isEqualTo(receipt.challenge().challengeDigest());
        assertThat(cancelReceipt.get()).isEqualTo(receipt.receiptDigest());
        assertThat(submission.get().path("runId").asText()).isEqualTo(request.runId().toString());
        assertThat(submission.get().path("deploymentRevisionId").asText())
                .isEqualTo(request.deploymentRevisionId().toString());
        assertThat(submission.get().path("agentVersionId").asText())
                .isEqualTo(request.agentVersionId().toString());
        assertThat(submission.get().path("runtimeId").asText())
                .isEqualTo(request.runtimeId().toString());
        assertThat(submission.get().path("artifact").path("uri").asText()).isEqualTo("oci://agent/pi:1");
        assertThat(submission.get().path("input").path("prompt").asText()).isEqualTo("hello");
        assertThat(submission.get().path("callbackBaseUrl").asText())
                .isEqualTo("https://platform.example/callbacks");
        assertThat(submission.get().has("mcpServers")).isFalse();
        assertThat(cancellation.get().path("requestedAt").asText()).isEqualTo(cancelledAt.toString());
        assertThat(cancellation.get().path("reason").asText()).isEqualTo("operator");
    }

    @Test
    void submitsSiblingMcpServersWithoutStuffingExactFourConfiguration() throws Exception {
        UUID runtimeId = UUID.randomUUID();
        RuntimeReadiness.Receipt receipt = receipt(runtimeId);
        AtomicReference<JsonNode> submission = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/health", exchange -> respond(exchange, 200, Map.of(
                "status", "ready",
                "readinessReceipt", Map.of(
                        "schemaVersion", RuntimeReadinessDigests.RECEIPT_SCHEMA,
                        "challengeDigest", receipt.challenge().challengeDigest(),
                        "receiptDigest", receipt.receiptDigest()))));
        server.createContext("/runtime/v1/runs", exchange -> {
            submission.set(json.readTree(exchange.getRequestBody()));
            respond(exchange, 202, Map.of(
                    "runId", submission.get().path("runId").asText(),
                    "sessionId", "pi-host-execution-mcp",
                    "acceptedAt", NOW.toString()));
        });
        server.start();

        String mcpServers = "["
                + "{\"id\":\"metrics-report\",\"transport\":\"streamable-http\","
                + "\"url\":\"https://mcp.example.internal/metrics-report\","
                + "\"auth\":{\"secretRef\":\"weaver/mcp/metrics-report-token\"},"
                + "\"toolAllowlist\":[\"metrics.get_summary\"]}]";
        RuntimeExecutionRequest request = new RuntimeExecutionRequest(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), runtimeId,
                "{\"resourceId\":\"wh-1\",\"prompt\":\"hello\"}", "http://127.0.0.1:1/attacker",
                "oci://agent/pi:1", "sha256:" + "a".repeat(64), "{\"entrypoint\":\"main\"}",
                "{\"policyId\":\"p\",\"policyVersion\":1,\"timeoutMs\":1000,\"maxOutputTokens\":128}",
                0, 1, null, RuntimeBindingAuthority.DURABLE_EXECUTION_PORT, mcpServers);

        PiRuntimeHttpTransport transport = transport();
        transport.readinessReceipt();
        assertThat(transport.submit(request, Duration.ofSeconds(1)).executionId())
                .isEqualTo("pi-host-execution-mcp");
        assertThat(submission.get().path("mcpServers")).hasSize(1);
        assertThat(submission.get().path("mcpServers").get(0).path("auth").path("secretRef").asText())
                .isEqualTo("weaver/mcp/metrics-report-token");
        assertThat(submission.get().path("runtimeId").asText()).isEqualTo(runtimeId.toString());
        assertThat(submission.get().toString()).doesNotContain("Bearer");
        assertThat(submission.get().has("configuration")).isFalse();
        assertThat(request.configurationJson()).contains("policyId");
    }

    @Test
    void forwardsConversationIdentitySoTheHostReusesDurableStorage() throws Exception {
        UUID runtimeId = UUID.randomUUID();
        UUID conversationId = UUID.randomUUID();
        RuntimeReadiness.Receipt receipt = receipt(runtimeId);
        AtomicReference<JsonNode> submission = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/health", exchange -> respond(exchange, 200, Map.of(
                "status", "ready",
                "readinessReceipt", Map.of(
                        "schemaVersion", RuntimeReadinessDigests.RECEIPT_SCHEMA,
                        "challengeDigest", receipt.challenge().challengeDigest(),
                        "receiptDigest", receipt.receiptDigest()))));
        server.createContext("/runtime/v1/runs", exchange -> {
            submission.set(json.readTree(exchange.getRequestBody()));
            respond(exchange, 202, Map.of(
                    "runId", submission.get().path("runId").asText(),
                    "sessionId", "pi-host-execution-conversation",
                    "acceptedAt", NOW.toString()));
        });
        server.start();

        var approved = PublicationFixtures.approved(runtimeId, true);
        RuntimeExecutionRequest request = new RuntimeExecutionRequest(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), runtimeId,
                "{\"message\":\"hello\"}", "http://127.0.0.1:1/attacker",
                approved.artifact().path("uri").asText(), approved.artifact().path("digest").asText(),
                approved.artifact().path("manifest").toString(),
                "{\"policyId\":\"p\",\"policyVersion\":1,\"timeoutMs\":1000,\"maxOutputTokens\":128}",
                0, 1, null, RuntimeBindingAuthority.DURABLE_EXECUTION_PORT, null, conversationId, approved.canonical());

        PiRuntimeHttpTransport transport = transport();
        transport.readinessReceipt();
        transport.submit(request, Duration.ofSeconds(1));

        assertThat(submission.get().path("agent").path("codeArtifactDigest").asText()).isEqualTo(PublicationFixtures.BUNDLE);
        assertThat(submission.get().path("agent").path("documentCanonical").asText()).isEqualTo(approved.canonical());
        // Without this field the host cannot find the conversation's storage and every turn
        // silently starts from an empty transcript.
        assertThat(submission.get().path("conversationId").asText()).isEqualTo(conversationId.toString());
    }

    @Test
    void prefersProviderNeutralExecutionIdWhenCompatibilitySessionIdIsAlsoPresent() throws Exception {
        UUID runtimeId = UUID.randomUUID();
        RuntimeReadiness.Receipt receipt = receipt(runtimeId);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/health", exchange -> respond(exchange, 200, Map.of(
                "status", "ready", "readinessReceipt", Map.of(
                        "schemaVersion", RuntimeReadinessDigests.RECEIPT_SCHEMA,
                        "challengeDigest", receipt.challenge().challengeDigest(),
                        "receiptDigest", receipt.receiptDigest()))));
        RuntimeExecutionRequest request = request(runtimeId);
        server.createContext("/runtime/v1/runs", exchange -> respond(exchange, 202, Map.of(
                "runId", request.runId().toString(), "executionId", "neutral-id", "sessionId", "legacy-id")));
        server.start();

        PiRuntimeHttpTransport transport = transport();
        transport.readinessReceipt();
        assertThat(transport.submit(request, Duration.ofSeconds(1)).executionId())
                .isEqualTo("neutral-id");
    }

    @Test
    void rejectsMalformedAcceptanceIdentityInsteadOfFallingBackFromInvalidExecutionId() throws Exception {
        UUID runtimeId = UUID.randomUUID();
        RuntimeReadiness.Receipt receipt = receipt(runtimeId);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/health", exchange -> respond(exchange, 200, Map.of(
                "status", "ready", "readinessReceipt", Map.of(
                        "schemaVersion", RuntimeReadinessDigests.RECEIPT_SCHEMA,
                        "challengeDigest", receipt.challenge().challengeDigest(),
                        "receiptDigest", receipt.receiptDigest()))));
        RuntimeExecutionRequest request = request(runtimeId);
        server.createContext("/runtime/v1/runs", exchange -> respond(exchange, 202, Map.of(
                "runId", request.runId().toString(), "executionId", 17, "sessionId", "legacy-id")));
        server.start();

        PiRuntimeHttpTransport transport = transport();
        transport.readinessReceipt();
        assertThatThrownBy(() -> transport.submit(request, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Pi host response is malformed");
    }

    @Test
    void rejectsAcceptanceWithoutEitherExecutionIdentitySpelling() throws Exception {
        UUID runtimeId = UUID.randomUUID();
        RuntimeReadiness.Receipt receipt = receipt(runtimeId);
        RuntimeExecutionRequest request = request(runtimeId);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/health", exchange -> respond(exchange, 200, Map.of(
                "status", "ready", "readinessReceipt", Map.of(
                        "schemaVersion", RuntimeReadinessDigests.RECEIPT_SCHEMA,
                        "challengeDigest", receipt.challenge().challengeDigest(),
                        "receiptDigest", receipt.receiptDigest()))));
        server.createContext("/runtime/v1/runs", exchange -> respond(exchange, 202,
                Map.of("runId", request.runId().toString(), "acceptedAt", NOW.toString())));
        server.start();

        PiRuntimeHttpTransport transport = transport();
        transport.readinessReceipt();
        assertThatThrownBy(() -> transport.submit(request, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Pi host response is malformed");
    }

    @Test
    void failsClosedForMalformedReadinessAndNeverUsesTheRunSuppliedEndpoint() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/health", exchange -> respond(exchange, 200, Map.of("status", "ready")));
        server.start();
        PiRuntimeHttpTransport transport = transport();

        assertThatThrownBy(transport::readinessReceipt)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Pi host readiness response is malformed");
        // A malformed observation clears the transport fence. No submission is
        // attempted, including against the endpoint advertised by the Run.
        assertThatThrownBy(() -> transport.submit(request(UUID.randomUUID()), Duration.ofSeconds(1)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Pi host readiness has not been observed");
    }

    @Test
    void rejectsHostEndpointPathsButAllowsCallbackPaths() {
        assertThatThrownBy(() -> new PiRuntimeHttpTransport(json,
                URI.create("https://pi.example/runtime-host"),
                URI.create("https://platform.example/callbacks/runtime"), "platform-only",
                Duration.ofSeconds(1), Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("invalid-pi-host-endpoint");

        PiRuntimeHttpTransport transport = new PiRuntimeHttpTransport(json,
                URI.create("https://pi.example/"),
                URI.create("https://platform.example/callbacks/runtime"), "platform-only",
                Duration.ofSeconds(1), Duration.ofSeconds(1));

        assertThat(transport).isNotNull();
    }

    @Test
    void rejectsBearerTokenTransportOverNonLoopbackHttp() {
        assertThatThrownBy(() -> new PiRuntimeHttpTransport(json,
                URI.create("http://pi.example"),
                URI.create("https://platform.example/callbacks"), "platform-only",
                Duration.ofSeconds(1), Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("invalid-pi-host-endpoint");

        assertThatThrownBy(() -> new PiRuntimeHttpTransport(json,
                URI.create("https://pi.example"),
                URI.create("http://platform.example/callbacks"), "platform-only",
                Duration.ofSeconds(1), Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("invalid-pi-callback-base-url");

        assertThat(new PiRuntimeHttpTransport(json,
                URI.create("http://[::1]:4317"),
                URI.create("http://[::1]:8080/callbacks"), "platform-only",
                Duration.ofSeconds(1), Duration.ofSeconds(1))).isNotNull();
    }

    @Test
    void refusesMutationsUntilReadinessHasBeenObserved() {
        PiRuntimeHttpTransport transport = new PiRuntimeHttpTransport(json,
                URI.create("https://pi.example"), URI.create("https://platform.example/callbacks"),
                "platform-only", Duration.ofSeconds(1), Duration.ofSeconds(1));
        RuntimeExecutionRequest request = request(UUID.randomUUID());

        assertThatThrownBy(() -> transport.submit(request, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Pi host readiness has not been observed");
        assertThatThrownBy(() -> transport.cancel(request, NOW, "operator", Duration.ofSeconds(1)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Pi host readiness has not been observed");
    }

    @Test
    void refusesOversizedOutboundBodiesBeforePublication() throws Exception {
        UUID runtimeId = UUID.randomUUID();
        RuntimeReadiness.Receipt receipt = receipt(runtimeId);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/health", exchange -> respond(exchange, 200, Map.of(
                "status", "ready",
                "readinessReceipt", Map.of(
                        "schemaVersion", RuntimeReadinessDigests.RECEIPT_SCHEMA,
                        "challengeDigest", receipt.challenge().challengeDigest(),
                        "receiptDigest", receipt.receiptDigest()))));
        server.start();
        PiRuntimeHttpTransport transport = transport();
        transport.readinessReceipt();
        RuntimeExecutionRequest oversized = request(runtimeId, "{\"value\":\"" + "x".repeat(1_048_576) + "\"}");

        assertThatThrownBy(() -> transport.submit(oversized, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Pi host submit request exceeds limit");
        assertThatThrownBy(() -> transport.cancel(request(runtimeId), NOW, "x".repeat(1_048_576),
                Duration.ofSeconds(1)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Pi host cancellation request exceeds limit");
    }

    @Test
    void durableHttpDispatchPreservesPermanentRejectionForFencedSettlement() throws Exception {
        var dispatch = request(UUID.randomUUID());
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/health", exchange -> respond(exchange, 200, Map.of("status", "ready")));
        server.createContext("/runtime/v1/runs", exchange -> {
            exchange.getRequestBody().readAllBytes();
            respond(exchange, 422, Map.of("code", "code-artifact-not-approved"));
        });
        server.start();
        var timeout = Duration.ofSeconds(1);
        var client = new PiRuntimeHttpTransport(json,
                URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                URI.create("https://platform.example/callbacks"), "platform-only", timeout, timeout, true);
        var port = new PiRuntimeExecutionPort(PiRuntimeGatewayProvider.developmentHttpHostRegistration(
                dispatch.runtimeId()::equals, client, dispatch.runtimeId(), timeout, timeout));
        var strategy = new RoutingRuntimeExecutionStrategy(client, java.util.List.of(port));

        var outcome = strategy.dispatch(dispatch, timeout);
        assertThat(outcome.status()).isEqualTo(RuntimeExecutionStrategy.DispatchStatus.REJECTED_BEFORE_ACCEPTANCE);
        assertThat(outcome.executionId()).isNull();
    }

    @Test
    void temporaryRefusalMustIdentifyTheExactRun() throws Exception {
        var dispatch = request(UUID.randomUUID());
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/runtime/v1/runs", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("X-Weaver-Run-Not-Accepted", dispatch.runId().toString());
            respond(exchange, 503, Map.of("code", "not-ready"));
        });
        server.start();
        var client = new PiRuntimeHttpTransport(json,
                URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                URI.create("https://platform.example/callbacks"), "platform-only",
                Duration.ofSeconds(1), Duration.ofSeconds(1), true);
        assertThatThrownBy(() -> client.submit(dispatch, Duration.ofSeconds(1)))
                .isInstanceOf(io.ecochain.weaver.platform.application.runtime.RuntimeRunGateway.SubmitNotAcceptedException.class);
        assertThatThrownBy(() -> client.submit(request(UUID.randomUUID()), Duration.ofSeconds(1)))
                .isInstanceOf(IllegalStateException.class);
    }

    private PiRuntimeHttpTransport transport() {
        return new PiRuntimeHttpTransport(json,
                URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                URI.create("https://platform.example/callbacks"), "platform-only",
                Duration.ofSeconds(1), Duration.ofSeconds(1));
    }

    private RuntimeExecutionRequest request(UUID runtimeId) {
        return request(runtimeId, "{\"prompt\":\"hello\"}");
    }

    private RuntimeExecutionRequest request(UUID runtimeId, String inputJson) {
        return new RuntimeExecutionRequest(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), runtimeId,
                inputJson, "http://127.0.0.1:1/attacker", "oci://agent/pi:1",
                "sha256:" + "a".repeat(64), "{\"entrypoint\":\"main\"}", "{}", 0, 1,
                null, RuntimeBindingAuthority.DURABLE_EXECUTION_PORT);
    }

    private RuntimeReadiness.Receipt receipt(UUID runtimeId) {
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

    private void respond(HttpExchange exchange, int status, Object body) throws java.io.IOException {
        byte[] bytes = json.writeValueAsString(body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
