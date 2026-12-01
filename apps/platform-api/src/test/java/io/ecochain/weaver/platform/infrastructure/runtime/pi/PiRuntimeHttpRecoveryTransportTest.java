package io.ecochain.weaver.platform.infrastructure.runtime.pi;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryPort;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PiRuntimeHttpRecoveryTransportTest {
    private static final UUID RUNTIME_ID = UUID.randomUUID();
    private static final UUID RUN_ID = UUID.randomUUID();

    @Test
    @SuppressWarnings("unchecked")
    void readsBoundedCandidatesAndRecoveryObservationWithPlatformCredential() throws Exception {
        var transport = transport();
        HttpClient http = mock(HttpClient.class);
        ReflectionTestUtils.setField(transport, "http", http);
        when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenAnswer(invocation -> {
            HttpRequest request = invocation.getArgument(0);
            assertThat(request.headers().firstValue("Authorization")).contains("Bearer platform-only");
            if (request.uri().getPath().endsWith("/recovery/candidates")) {
                assertThat(request.uri().getQuery()).isEqualTo("limit=4");
                return response("{\"schemaVersion\":\"weaver.runtime-recovery-candidates.v1\",\"runIds\":[\""
                        + RUN_ID + "\"]}");
            }
            assertThat(request.uri().getPath()).endsWith("/runtime/v1/runs/" + RUN_ID + "/recovery");
            return response("{\"schemaVersion\":\"weaver.runtime-recovery.v1\",\"runId\":\"" + RUN_ID
                    + "\",\"executionId\":\"pi-execution\",\"executionAccepted\":true,"
                    + "\"terminalSignal\":\"AMBIGUOUS\",\"observedAt\":\"2026-09-29T00:00:00Z\","
                    + "\"evidenceDigest\":\"sha256:0000000000000000000000000000000000000000000000000000000000000000\","
                    + "\"uncertaintyReason\":null,\"observedCursor\":-1,\"stateVersion\":0}");
        });

        assertThat(transport.recoveryCandidates(4)).containsExactly(RUN_ID);
        assertThat(transport.reconcile(RUN_ID)).isEqualTo(new RuntimeRecoveryPort.RecoveryResult(
                RUN_ID, RUNTIME_ID, "pi-execution", true, RuntimeRecoveryPort.TerminalSignal.AMBIGUOUS,
                Instant.parse("2026-09-29T00:00:00Z"),
                "sha256:0000000000000000000000000000000000000000000000000000000000000000", null, -1, 0));
    }

    @Test
    @SuppressWarnings("unchecked")
    void rejectsMalformedIdentityAndNon200ResponsesFailClosed() throws Exception {
        var transport = transport();
        HttpClient http = mock(HttpClient.class);
        ReflectionTestUtils.setField(transport, "http", http);
        HttpResponse<java.io.InputStream> malformed = response(
                "{\"schemaVersion\":\"weaver.runtime-recovery-candidates.v1\","
                        + "\"runIds\":[\"not-a-uuid\"]}");
        when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(malformed);
        assertThatThrownBy(() -> transport.recoveryCandidates(1)).isInstanceOf(IllegalStateException.class);

        HttpResponse<java.io.InputStream> unavailable = response(503, "SECRET must not be exposed");
        when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(unavailable);
        assertThatThrownBy(() -> transport.recoveryCandidates(1))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Pi recovery endpoint returned HTTP 503")
                .hasMessageNotContaining("SECRET");
    }

    @Test
    @SuppressWarnings("unchecked")
    void rejectsLegacyRecoveryResponsesWithoutCanonicalEvidenceFields() throws Exception {
        var transport = transport();
        HttpClient http = mock(HttpClient.class);
        ReflectionTestUtils.setField(transport, "http", http);
        HttpResponse<java.io.InputStream> legacy = response(
                "{\"schemaVersion\":\"weaver.runtime-recovery.v1\",\"runId\":\"" + RUN_ID
                        + "\",\"executionId\":\"pi-execution\",\"executionAccepted\":true,"
                        + "\"terminalSignal\":\"AMBIGUOUS\",\"observedAt\":\"2026-09-29T00:00:00Z\","
                        + "\"evidenceDigest\":\"sha256:0000000000000000000000000000000000000000000000000000000000000000\"}");
        when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(legacy);
        assertThatThrownBy(() -> transport.reconcile(RUN_ID))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("pi recovery response is malformed");
    }

    @Test
    @SuppressWarnings("unchecked")
    void rejectsMalformedUncertaintyReasons() throws Exception {
        var transport = transport();
        HttpClient http = mock(HttpClient.class);
        ReflectionTestUtils.setField(transport, "http", http);
        String[] malformedReasons = {"", "Launch", "launch_reason", "1-launch", "a".repeat(65)};
        for (String reason : malformedReasons) {
            HttpResponse<java.io.InputStream> malformed = response(
                    "{\"schemaVersion\":\"weaver.runtime-recovery.v1\",\"runId\":\"" + RUN_ID
                            + "\",\"executionId\":\"pi-execution\",\"executionAccepted\":true,"
                            + "\"terminalSignal\":\"AMBIGUOUS\",\"observedAt\":\"2026-09-29T00:00:00Z\","
                            + "\"evidenceDigest\":\"sha256:0000000000000000000000000000000000000000000000000000000000000000\","
                            + "\"uncertaintyReason\":\"" + reason
                            + "\",\"observedCursor\":12,\"stateVersion\":3}");
            when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(malformed);
            assertThatThrownBy(() -> transport.reconcile(RUN_ID))
                    .as("reason=%s", reason)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("pi recovery observation is malformed");
        }
    }

    @Test
    void rejectsBearerTokenTransportOverNonLoopbackHttp() {
        assertThatThrownBy(() -> new PiRuntimeHttpRecoveryTransport(new ObjectMapper(), RUNTIME_ID,
                URI.create("http://runtime.example"), "platform-only",
                Duration.ofSeconds(1), Duration.ofSeconds(2)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("invalid-pi-recovery-endpoint");
    }

    @Test
    void rejectsRecoveryEndpointPathsThatWouldBeDiscardedByAbsoluteWireRoutes() {
        assertThatThrownBy(() -> new PiRuntimeHttpRecoveryTransport(new ObjectMapper(), RUNTIME_ID,
                URI.create("https://runtime.example/prefix"), "platform-only",
                Duration.ofSeconds(1), Duration.ofSeconds(2)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("invalid-pi-recovery-endpoint");

        assertThat(new PiRuntimeHttpRecoveryTransport(new ObjectMapper(), RUNTIME_ID,
                URI.create("https://runtime.example/"), "platform-only",
                Duration.ofSeconds(1), Duration.ofSeconds(2))).isNotNull();
    }

    private static PiRuntimeHttpRecoveryTransport transport() {
        return new PiRuntimeHttpRecoveryTransport(new ObjectMapper(), RUNTIME_ID,
                URI.create("https://runtime.example"), "platform-only",
                Duration.ofSeconds(1), Duration.ofSeconds(2));
    }

    private static HttpResponse<java.io.InputStream> response(String body) {
        return response(200, body);
    }

    @SuppressWarnings("unchecked")
    private static HttpResponse<java.io.InputStream> response(int status, String body) {
        HttpResponse<java.io.InputStream> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.body()).thenReturn(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
        return response;
    }
}
