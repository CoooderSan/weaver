package io.ecochain.weaver.platform.infrastructure.runtime.pi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryPort;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Read-only HTTP bridge to the admitted Pi host's durable recovery surface. */
public final class PiRuntimeHttpRecoveryTransport implements PiRuntimeRecoveryTransport {
    private static final int MAX_RESPONSE_BYTES = 1_048_576;
    private static final Set<String> CANDIDATE_FIELDS = Set.of("schemaVersion", "runIds");
    private static final Set<String> RECOVERY_FIELDS = Set.of(
            "schemaVersion", "runId", "executionId", "executionAccepted", "terminalSignal", "observedAt",
            "evidenceDigest", "uncertaintyReason", "observedCursor", "stateVersion");
    private final ObjectMapper json;
    private final HttpClient http;
    private final UUID runtimeId;
    private final URI endpoint;
    private final String platformToken;
    private final Duration requestTimeout;

    public PiRuntimeHttpRecoveryTransport(ObjectMapper json, UUID runtimeId, URI endpoint,
                                          String platformToken, Duration connectTimeout,
                                          Duration requestTimeout) {
        this.json = Objects.requireNonNull(json, "json");
        this.runtimeId = Objects.requireNonNull(runtimeId, "runtimeId");
        this.endpoint = requireEndpoint(endpoint);
        this.platformToken = requireToken(platformToken);
        this.requestTimeout = requirePositive(requestTimeout, "requestTimeout");
        this.http = HttpClient.newBuilder()
                .connectTimeout(requirePositive(connectTimeout, "connectTimeout"))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    public List<UUID> recoveryCandidates(int limit) {
        if (limit < 1 || limit > 1_024) throw new IllegalArgumentException("invalid-pi-recovery-limit");
        JsonNode body = get("/runtime/v1/recovery/candidates?limit=" + limit);
        requireObject(body, CANDIDATE_FIELDS);
        if (!"weaver.runtime-recovery-candidates.v1".equals(text(body, "schemaVersion"))) {
            throw new IllegalStateException("pi recovery candidate schema is unsupported");
        }
        JsonNode runIds = body.get("runIds");
        if (runIds == null || !runIds.isArray() || runIds.size() > limit) {
            throw new IllegalStateException("pi recovery candidate batch is malformed");
        }
        List<UUID> candidates = new ArrayList<>(runIds.size());
        HashSet<UUID> unique = new HashSet<>();
        for (JsonNode value : runIds) {
            UUID runId = parseUuid(value);
            if (!unique.add(runId)) throw new IllegalStateException("pi recovery candidate batch is malformed");
            candidates.add(runId);
        }
        return List.copyOf(candidates);
    }

    @Override
    public RuntimeRecoveryPort.RecoveryResult reconcile(UUID runId) {
        Objects.requireNonNull(runId, "runId");
        JsonNode body = get("/runtime/v1/runs/" + runId + "/recovery");
        requireObject(body, RECOVERY_FIELDS);
        if (!"weaver.runtime-recovery.v1".equals(text(body, "schemaVersion"))) {
            throw new IllegalStateException("pi recovery schema is unsupported");
        }
        UUID observedRunId = parseUuid(body.get("runId"));
        if (!runId.equals(observedRunId)) throw new IllegalStateException("pi recovery returned a different Run identity");
        String executionId = text(body, "executionId");
        JsonNode accepted = body.get("executionAccepted");
        if (accepted == null || !accepted.isBoolean()) throw new IllegalStateException("pi recovery acceptance is malformed");
        RuntimeRecoveryPort.TerminalSignal terminalSignal;
        Instant observedAt;
        String evidenceDigest;
        String uncertaintyReason = null;
        long observedCursor = -1;
        long stateVersion = 0;
        try {
            terminalSignal = RuntimeRecoveryPort.TerminalSignal.valueOf(text(body, "terminalSignal"));
            observedAt = Instant.parse(text(body, "observedAt"));
            evidenceDigest = text(body, "evidenceDigest");
            if (!evidenceDigest.matches("sha256:[a-f0-9]{64}")) {
                throw new IllegalArgumentException("invalid evidence digest");
            }
            JsonNode reason = body.get("uncertaintyReason");
            if (!reason.isNull()) {
                if (!reason.isTextual() || !reason.textValue().matches("[a-z][a-z0-9-]{0,63}")) {
                    throw new IllegalArgumentException("invalid uncertainty reason");
                }
                uncertaintyReason = reason.textValue();
            }
            JsonNode cursor = body.get("observedCursor");
            if (!cursor.isIntegralNumber() || cursor.longValue() < -1) throw new IllegalArgumentException("invalid observed cursor");
            observedCursor = cursor.longValue();
            JsonNode version = body.get("stateVersion");
            if (!version.isIntegralNumber() || version.longValue() < 0) throw new IllegalArgumentException("invalid state version");
            stateVersion = version.longValue();
        } catch (RuntimeException invalid) {
            throw new IllegalStateException("pi recovery observation is malformed");
        }
        return new RuntimeRecoveryPort.RecoveryResult(
                observedRunId, runtimeId, executionId, accepted.booleanValue(), terminalSignal,
                observedAt, evidenceDigest, uncertaintyReason, observedCursor, stateVersion);
    }

    private JsonNode get(String path) {
        try {
            HttpRequest request = HttpRequest.newBuilder(endpoint.resolve(path))
                    .timeout(requestTimeout)
                    .header("Authorization", "Bearer " + platformToken)
                    .GET().build();
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream stream = response.body()) {
                if (response.statusCode() != 200) {
                    throw new IllegalStateException("Pi recovery endpoint returned HTTP " + response.statusCode());
                }
                byte[] bytes = stream.readNBytes(MAX_RESPONSE_BYTES + 1);
                if (bytes.length > MAX_RESPONSE_BYTES) throw new IllegalStateException("Pi recovery response exceeds limit");
                return json.readTree(bytes);
            }
        } catch (IllegalStateException failure) {
            throw failure;
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalStateException("Pi recovery observation failed", failure);
        }
    }

    private static void requireObject(JsonNode value, Set<String> expectedFields, Set<String>... alternatives) {
        if (value == null || !value.isObject()) throw new IllegalStateException("pi recovery response is malformed");
        HashSet<String> actual = new HashSet<>();
        value.fieldNames().forEachRemaining(actual::add);
        if (!actual.equals(expectedFields) && java.util.Arrays.stream(alternatives).noneMatch(actual::equals)) {
            throw new IllegalStateException("pi recovery response is malformed");
        }
    }

    private static String text(JsonNode object, String name) {
        JsonNode value = object.get(name);
        if (value == null || !value.isTextual()) throw new IllegalStateException("pi recovery response is malformed");
        return value.textValue();
    }

    private static UUID parseUuid(JsonNode value) {
        if (value == null || !value.isTextual()) throw new IllegalStateException("pi recovery identity is malformed");
        try {
            return UUID.fromString(value.textValue());
        } catch (IllegalArgumentException invalid) {
            throw new IllegalStateException("pi recovery identity is malformed");
        }
    }

    private static URI requireEndpoint(URI value) {
        Objects.requireNonNull(value, "endpoint");
        boolean https = "https".equalsIgnoreCase(value.getScheme());
        boolean loopbackHttp = "http".equalsIgnoreCase(value.getScheme()) && isLoopbackHost(value.getHost());
        // Recovery paths are absolute and therefore discard any configured
        // base path. Rejecting one here prevents a misleading endpoint such
        // as https://host/prefix from silently routing to a different host
        // surface than the operator intended.
        if (!(https || loopbackHttp)
                || value.getHost() == null || value.getUserInfo() != null
                || !(value.getPath().isEmpty() || "/".equals(value.getPath()))
                || value.getQuery() != null || value.getFragment() != null) {
            throw new IllegalArgumentException("invalid-pi-recovery-endpoint");
        }
        return value;
    }

    private static boolean isLoopbackHost(String host) {
        return "localhost".equalsIgnoreCase(host)
                || "127.0.0.1".equals(host)
                || "::1".equals(host)
                || "[::1]".equals(host)
                || "0:0:0:0:0:0:0:1".equals(host)
                || "[0:0:0:0:0:0:0:1]".equals(host);
    }

    private static String requireToken(String value) {
        Objects.requireNonNull(value, "platformToken");
        if (value.isBlank() || value.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("invalid-pi-recovery-token");
        }
        return value;
    }

    private static Duration requirePositive(Duration value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isZero() || value.isNegative()) throw new IllegalArgumentException("invalid-pi-recovery-timeout");
        return value;
    }
}
