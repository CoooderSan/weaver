package io.ecochain.weaver.platform.infrastructure.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.ecochain.weaver.platform.domain.model.Run;
import io.ecochain.weaver.platform.application.pool.ConversationStickyService;
import io.ecochain.weaver.platform.application.publication.PublicationFixtures;
import io.ecochain.weaver.platform.application.runtime.RuntimeBindingAuthority;
import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionRequest;
import io.ecochain.weaver.platform.application.runtime.RuntimeRunGateway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class RuntimeAdapterClientTest {
    private static final ConversationStickyService STICKY = mock(ConversationStickyService.class);

    @ParameterizedTest
    @ValueSource(strings = {" ", "session\nforged", "session\u0000forged", "session\u007fforged", "session\u0085forged"})
    void rejectsInvalidWireSessionIdentityBeforeMappingItToExecutionIdentity(String sessionId) throws Exception {
        rejectsInvalidWireSessionIdentity(sessionId);
    }

    @Test
    void rejectsWireSessionIdentityThatExceedsPersistenceCapacity() throws Exception {
        rejectsInvalidWireSessionIdentity("x".repeat(256));
        rejectsInvalidWireSessionIdentity("😀".repeat(128));
    }

    private void rejectsInvalidWireSessionIdentity(String sessionId) throws Exception {
        ObjectMapper json = new ObjectMapper();
        UUID runId = UUID.randomUUID();
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/runtime/v1/runs", exchange -> {
            byte[] response = json.writeValueAsBytes(new RuntimeAcceptance(runId, sessionId));
            exchange.sendResponseHeaders(202, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            Run run = new Run(runId, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "{}", Instant.now());
            var data = request(run,
                    "http://localhost:" + server.getAddress().getPort(), "oci://registry/agent:1",
                    "sha256:" + "a".repeat(64), "{}", "{}", 1);
            var client = new RuntimeAdapterClient(json, STICKY, "platform-only", URI.create("https://platform.example"),
                    Duration.ofSeconds(1));

            assertThatThrownBy(() -> client.submit(data, Duration.ofSeconds(2)))
                    .isInstanceOf(RuntimeAdapterClient.RetryableRuntimeException.class);
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void bindsCodeDigestOnlyForExternalArtifacts(boolean code) throws Exception {
        ObjectMapper json = new ObjectMapper();
        UUID runtime = UUID.randomUUID();
        UUID run = UUID.randomUUID();
        var approved = PublicationFixtures.approved(runtime, code);
        var received = new AtomicReference<JsonNode>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/runtime/v1/runs", exchange -> {
            received.set(json.readTree(exchange.getRequestBody()).get("agent"));
            byte[] response = json.writeValueAsBytes(new RuntimeAcceptance(run, "example"));
            exchange.sendResponseHeaders(202, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            RuntimeAdapterClient client = new RuntimeAdapterClient(json, STICKY, "platform-only",
                    URI.create("https://platform.example"), Duration.ofSeconds(1));
            var request = new RuntimeExecutionRequest(run, UUID.randomUUID(), UUID.randomUUID(), runtime,
                    "{}", "http://127.0.0.1:" + server.getAddress().getPort(),
                    approved.artifact().path("uri").asText(), approved.artifact().path("digest").asText(),
                    approved.artifact().path("manifest").toString(), "{}", 0, 1, null,
                    RuntimeBindingAuthority.GATEWAY, null, null, approved.canonical());
            client.submit(request, Duration.ofSeconds(2));
            assertThat(received.get().path("documentCanonical").asText()).isEqualTo(approved.canonical());
            assertThat(received.get().has("codeArtifactDigest")).isEqualTo(code);
            if (code) assertThat(received.get().path("codeArtifactDigest").asText()).isEqualTo(PublicationFixtures.BUNDLE);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void sendsOriginalIdentityArtifactCallbackAndPlatformCredential() throws Exception {
        ObjectMapper json = new ObjectMapper();
        AtomicReference<String> authorization = new AtomicReference<>();
        AtomicReference<JsonNode> requestBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        UUID runId = UUID.randomUUID();
        server.createContext("/runtime/v1/runs", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            requestBody.set(json.readTree(exchange.getRequestBody()));
            byte[] response = json.writeValueAsBytes(new RuntimeAcceptance(runId, "x".repeat(255)));
            exchange.sendResponseHeaders(202, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            UUID revisionId = UUID.randomUUID();
            UUID versionId = UUID.randomUUID();
            Run run = new Run(runId, revisionId, versionId, UUID.randomUUID(),
                    "{\"prompt\":\"hello\"}", Instant.parse("2026-09-05T00:00:00Z"));
            RuntimeExecutionRequest dispatch = request(
                    run, "http://localhost:" + server.getAddress().getPort(),
                    "oci://registry.example/agent:1.0.0", "sha256:" + "a".repeat(64),
                    "{\"entrypoint\":\"preset:generic\"}", "{}", 7);
            RuntimeAdapterClient client = new RuntimeAdapterClient(json, STICKY, "platform-only",
                    URI.create("https://platform.example/callback-root"), Duration.ofSeconds(1));

            RuntimeAdapterClient.Accepted first = client.submit(dispatch, Duration.ofSeconds(2));
            RuntimeAdapterClient.Accepted replay = client.submit(dispatch, Duration.ofSeconds(2));

            assertThat(first.executionId()).isEqualTo("x".repeat(255));
            assertThat(replay).isEqualTo(first);
            assertThat(authorization.get()).isEqualTo("Bearer platform-only");
            assertThat(requestBody.get().path("runId").asText()).isEqualTo(runId.toString());
            assertThat(requestBody.get().path("deploymentRevisionId").asText()).isEqualTo(revisionId.toString());
            assertThat(requestBody.get().path("agentVersionId").asText()).isEqualTo(versionId.toString());
            assertThat(requestBody.get().path("runtimeId").asText()).isEqualTo(run.runtimeId().toString());
            assertThat(requestBody.get().path("artifact").path("uri").asText())
                    .isEqualTo("oci://registry.example/agent:1.0.0");
            assertThat(requestBody.get().path("artifact").path("digest").asText())
                    .isEqualTo("sha256:" + "a".repeat(64));
            assertThat(requestBody.get().path("callbackBaseUrl").asText())
                    .isEqualTo("https://platform.example/callback-root");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void acceptsProviderNeutralExecutionIdentityWithoutRequiringLegacySessionField() throws Exception {
        ObjectMapper json = new ObjectMapper();
        UUID runId = UUID.randomUUID();
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/runtime/v1/runs", exchange -> {
            byte[] response = json.writeValueAsBytes(java.util.Map.of(
                    "runId", runId.toString(),
                    "executionId", "pi-execution-1",
                    "acceptedAt", "2026-09-05T00:00:00Z"));
            exchange.sendResponseHeaders(202, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            Run run = new Run(runId, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "{}", Instant.now());
            RuntimeAdapterClient client = new RuntimeAdapterClient(json, STICKY, "platform-only",
                    URI.create("https://platform.example"), Duration.ofSeconds(1));

            assertThat(client.submit(request(run,
                    "http://localhost:" + server.getAddress().getPort(), "fixture",
                    "sha256:" + "a".repeat(64), "{}", "{}", 1), Duration.ofSeconds(2)).executionId())
                    .isEqualTo("pi-execution-1");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void sendsCancellationToTheAddressedRuntimeWithThePlatformCredential() throws Exception {
        ObjectMapper json = new ObjectMapper();
        AtomicReference<String> authorization = new AtomicReference<>();
        AtomicReference<JsonNode> requestBody = new AtomicReference<>();
        UUID runId = UUID.randomUUID();
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/runtime/v1/runs/" + runId + "/cancel", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            requestBody.set(json.readTree(exchange.getRequestBody()));
            exchange.sendResponseHeaders(202, -1);
            exchange.close();
        });
        server.start();
        try {
            Run run = new Run(runId, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                    "{}", Instant.parse("2026-09-05T00:00:00Z"));
            RuntimeExecutionRequest dispatch = request(run,
                    "http://localhost:" + server.getAddress().getPort(), "oci://registry/agent:1",
                    "sha256:" + "a".repeat(64), "{}", "{}", 1);
            RuntimeAdapterClient client = new RuntimeAdapterClient(json, STICKY, "platform-only",
                    URI.create("https://platform.example"), Duration.ofSeconds(1));
            Instant requestedAt = Instant.parse("2026-09-05T00:01:00Z");

            client.cancel(dispatch, requestedAt, "user requested", Duration.ofSeconds(2));

            assertThat(authorization.get()).isEqualTo("Bearer platform-only");
            assertThat(requestBody.get().path("requestedAt").asText()).isEqualTo(requestedAt.toString());
            assertThat(requestBody.get().path("reason").asText()).isEqualTo("user requested");
        } finally {
            server.stop(0);
        }
    }

    private record RuntimeAcceptance(UUID runId, String sessionId) {}

    @ParameterizedTest
    @ValueSource(strings = {"exact", "wrong-run", "duplicate", "wrong-status"})
    void onlyAnExplicitSingleTemporaryRefusalAllowsRebinding(String mode) throws Exception {
        UUID runId = UUID.randomUUID();
        UUID conversation = UUID.randomUUID();
        var sticky = mock(ConversationStickyService.class);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/runtime/v1/runs", exchange -> {
            exchange.getRequestBody().readAllBytes();
            String name = "X-Weaver-Run-Not-Accepted";
            exchange.getResponseHeaders().add(name, mode.equals("wrong-run") ? UUID.randomUUID().toString() : runId.toString());
            if (mode.equals("duplicate")) exchange.getResponseHeaders().add(name, runId.toString());
            exchange.sendResponseHeaders(mode.equals("wrong-status") ? 500 : 503, -1);
            exchange.close();
        });
        server.start();
        try {
            var data = new RuntimeExecutionRequest(runId, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                    "{}", "http://127.0.0.1:" + server.getAddress().getPort(), "fixture", "sha256:" + "a".repeat(64),
                    "{}", "{}", 0, 1, null, RuntimeBindingAuthority.GATEWAY, null, conversation);
            var client = new RuntimeAdapterClient(new ObjectMapper(), sticky, "platform-only",
                    URI.create("https://platform.example"), Duration.ofSeconds(1));
            assertThatThrownBy(() -> client.submit(data, Duration.ofSeconds(2)))
                    .isInstanceOf(mode.equals("exact") ? RuntimeRunGateway.SubmitNotAcceptedException.class
                            : RuntimeAdapterClient.RetryableRuntimeException.class);
            org.mockito.Mockito.verify(sticky).clearForRebind(conversation);
        } finally {
            server.stop(0);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void internalBodyReplayMakesEven422AmbiguousAndPreservesContentLength() throws Exception {
        var client = new RuntimeAdapterClient(new ObjectMapper(), STICKY, "platform-only",
                URI.create("http://127.0.0.1:1"), Duration.ofSeconds(1));
        var http = org.mockito.Mockito.mock(java.net.http.HttpClient.class);
        org.springframework.test.util.ReflectionTestUtils.setField(client, "http", http);
        java.net.http.HttpResponse<String> response = org.mockito.Mockito.mock(java.net.http.HttpResponse.class);
        org.mockito.Mockito.when(response.statusCode()).thenReturn(422);
        org.mockito.Mockito.when(http.send(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(invocation -> {
                    java.net.http.HttpRequest request = invocation.getArgument(0);
                    var publisher = request.bodyPublisher().orElseThrow();
                    assertThat(publisher.contentLength()).isPositive();
                    for (int i = 0; i < 2; i++) {
                        var bytes = new java.io.ByteArrayOutputStream();
                        publisher.subscribe(new java.util.concurrent.Flow.Subscriber<java.nio.ByteBuffer>() {
                            public void onSubscribe(java.util.concurrent.Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
                            public void onNext(java.nio.ByteBuffer value) { byte[] chunk = new byte[value.remaining()]; value.get(chunk); bytes.writeBytes(chunk); }
                            public void onError(Throwable failure) { throw new AssertionError(failure); }
                            public void onComplete() { assertThat(bytes.size()).isEqualTo(publisher.contentLength()); }
                        });
                    }
                    return response;
                });
        Run run = new Run(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "{}", Instant.now());
        var data = request(run, "http://127.0.0.1:1", "fixture", "sha256:" + "a".repeat(64), "{}", "{}", 1);
        assertThatThrownBy(() -> client.submit(data, Duration.ofSeconds(1)))
                .isInstanceOf(RuntimeAdapterClient.RetryableRuntimeException.class)
                .hasMessage("Runtime rejected submit with HTTP 422");
        org.mockito.Mockito.when(response.statusCode()).thenReturn(503);
        org.mockito.Mockito.when(response.headers()).thenReturn(java.net.http.HttpHeaders.of(
                java.util.Map.of("X-Weaver-Run-Not-Accepted", java.util.List.of(run.id().toString())), (k, v) -> true));
        assertThatThrownBy(() -> client.submit(data, Duration.ofSeconds(1)))
                .isInstanceOf(RuntimeAdapterClient.RetryableRuntimeException.class)
                .hasMessage("Runtime rejected submit with HTTP 503");
    }

    @Test
    void submitDoesNotFollowRedirectToARejectionEndpoint() throws Exception {
        var targetCalls = new java.util.concurrent.atomic.AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/runtime/v1/runs", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Location", "/reject");
            exchange.sendResponseHeaders(307, -1); exchange.close();
        });
        server.createContext("/reject", exchange -> { targetCalls.incrementAndGet(); exchange.sendResponseHeaders(422, -1); exchange.close(); });
        server.start();
        try {
            var client = new RuntimeAdapterClient(new ObjectMapper(), STICKY, "platform-only", URI.create("http://127.0.0.1:1"), Duration.ofSeconds(1));
            Run run = new Run(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "{}", Instant.now());
            var data = request(run, "http://localhost:" + server.getAddress().getPort(), "fixture", "sha256:" + "a".repeat(64), "{}", "{}", 1);
            assertThatThrownBy(() -> client.submit(data, Duration.ofSeconds(1))).isInstanceOf(RuntimeAdapterClient.RetryableRuntimeException.class);
            assertThat(targetCalls).hasValue(0);
        } finally { server.stop(0); }
    }

    @ParameterizedTest
    @ValueSource(ints = {422, 202, 400, 401, 409, 413, 429, 500, 503})
    void only422IsTypedRejectionAndUntrustedResponseTextIsNeverExposed(int status) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        String malicious = "SECRET-token <script>alert(1)</script> /private/credential.json";
        server.createContext("/runtime/v1/runs", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] response = malicious.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, response.length);
            exchange.getResponseBody().write(response); exchange.close();
        });
        server.start();
        try {
            Run run = new Run(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "{}", Instant.now());
            var data = request(run, "http://localhost:" + server.getAddress().getPort(),
                    "weaver-agent-data:fixture", "sha256:" + "a".repeat(64), "{}", "{}", 1);
            var client = new RuntimeAdapterClient(new ObjectMapper(), STICKY, "platform-only",
                    URI.create("http://127.0.0.1:1"), Duration.ofSeconds(1));
            assertThatThrownBy(() -> client.submit(data, Duration.ofSeconds(2)))
                    .isInstanceOf(status == 422 ? RuntimeRunGateway.SubmitRejectedException.class : RuntimeAdapterClient.RetryableRuntimeException.class)
                    .hasMessageNotContaining("SECRET-token").hasMessageNotContaining("<script>").hasMessageNotContaining("credential.json");
            if (status == 422) {
                assertThatThrownBy(() -> client.submit(data, Duration.ofSeconds(2)))
                        .hasMessage("Runtime rejected submit before acceptance (HTTP 422)").hasNoCause();
            }
        } finally { server.stop(0); }
    }
    private static RuntimeExecutionRequest request(Run run, String endpoint, String artifactUri,
                                                   String digest, String manifestJson,
                                                   String configurationJson, long fencingToken) {
        return new RuntimeExecutionRequest(run.id(), run.deploymentRevisionId(), run.agentVersionId(),
                run.runtimeId(), run.inputJson(), endpoint, artifactUri, digest, manifestJson,
                configurationJson, run.stateVersion(), fencingToken, run.sessionId(),
                RuntimeBindingAuthority.GATEWAY);
    }

}
