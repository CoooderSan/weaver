package io.ecochain.weaver.platform.infrastructure.runtime.pi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionRequest;
import io.ecochain.weaver.platform.application.runtime.RuntimeRunGateway;
import io.ecochain.weaver.platform.infrastructure.runtime.RuntimeDispatchAgentDocument;
import io.ecochain.weaver.platform.infrastructure.runtime.RuntimeDispatchEnvelope;
import io.ecochain.weaver.platform.infrastructure.runtime.RuntimeDispatchMcpServers;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Fixed-endpoint HTTP transport for an admitted, separately hosted Pi runtime.
 *
 * <p>The transport speaks only Weaver's provider-neutral runtime wire contract.
 * In particular it never imports a Pi SDK type and never follows the endpoint
 * carried by a Run request: host routing is fixed by the composition root.</p>
 */
public final class PiRuntimeHttpTransport implements RuntimeRunGateway {
    private static final int MAX_REQUEST_BYTES = 1_048_576;
    private static final int MAX_RESPONSE_BYTES = 1_048_576;
    private static final Set<String> HEALTH_FIELDS = Set.of("status", "readinessReceipt");
    private static final Set<String> RECEIPT_FIELDS = Set.of("schemaVersion", "challengeDigest", "receiptDigest");
    private final ObjectMapper json;
    private final HttpClient http;
    private final URI endpoint;
    private final URI callbackBaseUrl;
    private final String platformToken;
    private final Duration readinessTimeout;
    private final boolean developmentMode;
    private final AtomicReference<PiRuntimeReadinessAttestation.ReceiptReference> observedReadiness = new AtomicReference<>();

    public PiRuntimeHttpTransport(ObjectMapper json, URI endpoint, URI callbackBaseUrl,
                                  String platformToken, Duration connectTimeout,
                                  Duration readinessTimeout) {
        this(json, endpoint, callbackBaseUrl, platformToken, connectTimeout, readinessTimeout, false);
    }

    /**
     * Development hosts use the legacy provider-neutral HTTP surface without
     * a durable readiness receipt.  This mode is only wired by the explicit
     * development composition root; production transport keeps the receipt
     * fence enabled by default.
     */
    public PiRuntimeHttpTransport(ObjectMapper json, URI endpoint, URI callbackBaseUrl,
                                  String platformToken, Duration connectTimeout,
                                  Duration readinessTimeout, boolean developmentMode) {
        this.json = Objects.requireNonNull(json, "json");
        this.endpoint = requireRootBaseUrl(endpoint, "invalid-pi-host-endpoint");
        this.callbackBaseUrl = requireCallbackBaseUrl(callbackBaseUrl, "invalid-pi-callback-base-url");
        this.platformToken = requireToken(platformToken);
        this.readinessTimeout = requirePositive(readinessTimeout, "readinessTimeout");
        this.developmentMode = developmentMode;
        this.http = HttpClient.newBuilder()
                .connectTimeout(requirePositive(connectTimeout, "connectTimeout"))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /** Reads the opaque readiness reference exposed by the host health boundary. */
    PiRuntimeReadinessAttestation.ReceiptReference readinessReceipt() {
        // A failed refresh must not leave an earlier incarnation eligible for
        // dispatch. The host independently compares the captured reference on
        // every mutating request.
        observedReadiness.set(null);
        try {
            HttpRequest request = request("/health", readinessTimeout).GET().build();
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            JsonNode body = readBody(response, 200, "Pi host readiness");
            requireFields(body, HEALTH_FIELDS, "Pi host readiness response is malformed");
            if (!"ready".equals(text(body, "status"))) {
                throw new IllegalStateException("Pi host is not ready");
            }
            JsonNode receipt = body.get("readinessReceipt");
            requireFields(receipt, RECEIPT_FIELDS, "Pi host readiness receipt is malformed");
            String schemaVersion = text(receipt, "schemaVersion");
            String challengeDigest = digest(receipt, "challengeDigest");
            String receiptDigest = digest(receipt, "receiptDigest");
            var reference = new PiRuntimeReadinessAttestation.ReceiptReference(
                    schemaVersion, challengeDigest, receiptDigest);
            observedReadiness.set(reference);
            return reference;
        } catch (IllegalStateException failure) {
            throw failure;
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalStateException("Pi host readiness observation failed", failure);
        }
    }

    /** Development-only health probe used by the opt-in local composition. */
    boolean probeReady() {
        try {
            HttpRequest request = request("/health", readinessTimeout).GET().build();
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            JsonNode body = readBody(response, 200, "Pi host readiness");
            return response.statusCode() == 200 && "ready".equals(text(body, "status"));
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            return false;
        }
    }

    @Override
    public Accepted submit(RuntimeExecutionRequest dispatch, Duration timeout) {
        Objects.requireNonNull(dispatch, "dispatch");
        Duration boundedTimeout = requirePositive(timeout, "timeout");
        try {
            var reference = developmentMode ? null : requireObservedReadiness();
            var body = RuntimeDispatchEnvelope.body(json, dispatch, callbackBaseUrl.toString());
            // The admitted agent document travels with the Run; the runtime cannot execute an
            // agent it was never told about.
            RuntimeDispatchAgentDocument.put(body, dispatch);
            // 会话身份是 host 复用 durable storage 的前提；丢了它，多轮就退化成单轮。
            if (dispatch.conversationId() != null) {
                body.put("conversationId", dispatch.conversationId().toString());
            }
            // sibling mcpServers：omit/[] 不写字段，避免误触发 remote mount
            RuntimeDispatchMcpServers.putSibling(body, dispatch, json);

            byte[] encoded = json.writeValueAsBytes(body);
            requireRequestLimit(encoded, "Pi host submit");
            AtomicInteger publications = new AtomicInteger();
            var delegate = HttpRequest.BodyPublishers.ofByteArray(encoded);
            var publisher = HttpRequest.BodyPublishers.fromPublisher(subscriber -> {
                publications.incrementAndGet();
                delegate.subscribe(subscriber);
            }, encoded.length);
            HttpRequest.Builder requestBuilder = request("/runtime/v1/runs", boundedTimeout)
                    .header("Content-Type", "application/json")
                    .POST(publisher);
            if (reference != null) {
                requestBuilder.header("X-Weaver-Readiness-Challenge-Digest", reference.challengeDigest())
                        .header("X-Weaver-Readiness-Receipt-Digest", reference.receiptDigest());
            }
            HttpRequest request = requestBuilder.build();
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (RuntimeDispatchEnvelope.explicitlyNotAccepted(dispatch, response, publications.get())) {
                response.body().close();
                throw new SubmitNotAcceptedException();
            }
            if (response.statusCode() == 422 && publications.get() == 1) {
                response.body().close();
                throw new SubmitRejectedException();
            }
            JsonNode accepted = readBody(response, 202, "Pi host submit");
            if (!dispatch.runId().toString().equals(text(accepted, "runId"))) {
                throw new IllegalStateException("Pi host returned an invalid acceptance identity");
            }
            try {
                return new Accepted(acceptedExecutionId(accepted));
            } catch (IllegalArgumentException invalid) {
                throw new IllegalStateException("Pi host returned an invalid acceptance identity", invalid);
            }
        } catch (SubmitNotAcceptedException | SubmitRejectedException failure) {
            throw failure;
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            if (failure instanceof IllegalStateException state) throw state;
            throw new IllegalStateException("Pi host submit failed", failure);
        }
    }

    @Override
    public void cancel(RuntimeExecutionRequest dispatch, Instant requestedAt,
                       String reason, Duration timeout) {
        Objects.requireNonNull(dispatch, "dispatch");
        Objects.requireNonNull(requestedAt, "requestedAt");
        Objects.requireNonNull(reason, "reason");
        try {
            var reference = developmentMode ? null : requireObservedReadiness();
            byte[] body = json.writeValueAsBytes(json.createObjectNode()
                    .put("requestedAt", requestedAt.toString())
                    .put("reason", reason));
            requireRequestLimit(body, "Pi host cancellation");
            HttpRequest.Builder requestBuilder = request("/runtime/v1/runs/" + dispatch.runId() + "/cancel",
                    requirePositive(timeout, "timeout"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body));
            if (reference != null) {
                requestBuilder.header("X-Weaver-Readiness-Challenge-Digest", reference.challengeDigest())
                        .header("X-Weaver-Readiness-Receipt-Digest", reference.receiptDigest());
            }
            HttpRequest request = requestBuilder.build();
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream ignored = response.body()) {
                if (response.statusCode() != 202) {
                    throw new IllegalStateException("Pi host cancellation returned HTTP " + response.statusCode());
                }
            }
        } catch (IllegalStateException failure) {
            throw failure;
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalStateException("Pi host cancellation failed", failure);
        }
    }

    private HttpRequest.Builder request(String path, Duration timeout) {
        return HttpRequest.newBuilder(endpoint.resolve(path))
                .timeout(timeout)
                .header("Authorization", "Bearer " + platformToken);
    }

    private JsonNode readBody(HttpResponse<InputStream> response, int expectedStatus, String operation) throws Exception {
        try (InputStream stream = response.body()) {
            if (response.statusCode() != expectedStatus) {
                throw new IllegalStateException(operation + " returned HTTP " + response.statusCode());
            }
            byte[] bytes = stream.readNBytes(MAX_RESPONSE_BYTES + 1);
            if (bytes.length > MAX_RESPONSE_BYTES) throw new IllegalStateException(operation + " response exceeds limit");
            return json.readTree(bytes);
        }
    }

    private static void requireRequestLimit(byte[] body, String operation) {
        if (body.length > MAX_REQUEST_BYTES) {
            throw new IllegalStateException(operation + " request exceeds limit");
        }
    }

    private static void requireFields(JsonNode value, Set<String> expected, String message) {
        if (value == null || !value.isObject()) throw new IllegalStateException(message);
        HashSet<String> actual = new HashSet<>();
        value.fieldNames().forEachRemaining(actual::add);
        if (!actual.equals(expected)) throw new IllegalStateException(message);
    }

    private static String digest(JsonNode object, String name) {
        String value = text(object, name);
        if (!value.matches("sha256:[a-f0-9]{64}")) {
            throw new IllegalStateException("Pi host readiness receipt is malformed");
        }
        return value;
    }

    private static String text(JsonNode object, String name) {
        JsonNode value = object == null ? null : object.get(name);
        if (value == null || !value.isTextual()) throw new IllegalStateException("Pi host response is malformed");
        return value.textValue();
    }

    /**
     * The provider-neutral contract calls this identity executionId. Older
     * runtime-adapter hosts expose the same opaque identity as sessionId;
     * accept that compatibility spelling only when executionId is absent and
     * both values are strictly textual when present.
     */
    private static String acceptedExecutionId(JsonNode accepted) {
        JsonNode executionId = accepted == null ? null : accepted.get("executionId");
        if (executionId != null) {
            if (!executionId.isTextual()) throw new IllegalStateException("Pi host response is malformed");
            return executionId.textValue();
        }
        JsonNode sessionId = accepted == null ? null : accepted.get("sessionId");
        if (sessionId == null || !sessionId.isTextual()) {
            throw new IllegalStateException("Pi host response is malformed");
        }
        return sessionId.textValue();
    }

    private PiRuntimeReadinessAttestation.ReceiptReference requireObservedReadiness() {
        var reference = observedReadiness.get();
        if (reference == null) throw new IllegalStateException("Pi host readiness has not been observed");
        return reference;
    }

    private static URI requireRootBaseUrl(URI value, String error) {
        requireHttpUri(value, error);
        if (!(value.getPath().isEmpty() || "/".equals(value.getPath()))) {
            throw new IllegalArgumentException(error);
        }
        return value;
    }

    private static URI requireCallbackBaseUrl(URI value, String error) {
        requireHttpUri(value, error);
        return value;
    }

    private static void requireHttpUri(URI value, String error) {
        Objects.requireNonNull(value, "URI");
        boolean https = "https".equalsIgnoreCase(value.getScheme());
        boolean loopbackHttp = "http".equalsIgnoreCase(value.getScheme()) && isLoopbackHost(value.getHost());
        if (!(https || loopbackHttp)
                || value.getHost() == null || value.getUserInfo() != null
                || value.getQuery() != null || value.getFragment() != null) {
            throw new IllegalArgumentException(error);
        }
    }

    /**
     * Plain HTTP is only acceptable for an explicitly local fixture.  The
     * transport carries a bearer token, so allowing arbitrary HTTP endpoints
     * would turn a configuration mistake into credential disclosure.
     */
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
            throw new IllegalArgumentException("invalid-pi-host-token");
        }
        return value;
    }

    private static Duration requirePositive(Duration value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isZero() || value.isNegative()) throw new IllegalArgumentException(name + " must be positive");
        return value;
    }
}
