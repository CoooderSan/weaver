package io.ecochain.weaver.platform.infrastructure.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.application.pool.ConversationStickyService;
import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionRequest;
import io.ecochain.weaver.platform.application.runtime.RuntimeRunGateway;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

@Component
public class RuntimeAdapterClient implements RuntimeRunGateway {
    private final ObjectMapper json;
    private final HttpClient http;
    private final String platformToken;
    private final URI callbackBaseUrl;
    private final ConversationStickyService sticky;

    public RuntimeAdapterClient(ObjectMapper json,
                                ConversationStickyService sticky,
                                @Value("${weaver.platform.local.platform-token}") String platformToken,
                                @Value("${weaver.platform.public-base-url}") URI callbackBaseUrl,
                                @Value("${weaver.platform.runtime.connect-timeout:PT2S}") Duration connectTimeout) {
        this.json = json;
        this.sticky = sticky;
        this.platformToken = platformToken;
        this.callbackBaseUrl = callbackBaseUrl;
        this.http = HttpClient.newBuilder().connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    @Override
    public Accepted submit(RuntimeExecutionRequest dispatch, Duration timeout) {
        try {
            var body = RuntimeDispatchEnvelope.body(json, dispatch, callbackBaseUrl.toString());
            // The admitted agent document travels with the Run; the runtime cannot execute an
            // agent it was never told about.
            RuntimeDispatchAgentDocument.put(body, dispatch);
            // Conversation identity is what lets the runtime reuse durable storage.
            if (dispatch.conversationId() != null) body.put("conversationId", dispatch.conversationId().toString());
            // sibling mcpServers：与 exact-4 configuration 分离透传
            RuntimeDispatchMcpServers.putSibling(body, dispatch, json);
            AtomicInteger publications = new AtomicInteger();
            var encoded = HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body));
            var publisher = HttpRequest.BodyPublishers.fromPublisher(subscriber -> {
                publications.incrementAndGet();
                encoded.subscribe(subscriber);
            }, encoded.contentLength());
            URI endpoint = URI.create(dispatch.runtimeEndpoint()).resolve("/runtime/v1/runs");
            HttpRequest request = HttpRequest.newBuilder(endpoint)
                    .timeout(timeout)
                    .header("Authorization", "Bearer " + platformToken)
                    .header("Content-Type", "application/json")
                    .POST(publisher)
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            // Never use untrusted response text as persisted failure evidence.
            // HttpClient may retry internally (including with operator-enabled POST retries).
            // A later rejection cannot disprove acceptance of a previous body publication.
            if (response.statusCode() == 422 && publications.get() == 1) throw new SubmitRejectedException();
            if (response.statusCode() != 202) {
                // sticky 目标 NotReady：清粘，允许下一轮改挂到其它 Ready 副本
                if (dispatch.conversationId() != null && response.statusCode() >= 500) {
                    sticky.clearForRebind(dispatch.conversationId());
                }
                if (RuntimeDispatchEnvelope.explicitlyNotAccepted(dispatch, response, publications.get())) {
                    throw new SubmitNotAcceptedException();
                }
                throw new RetryableRuntimeException("Runtime rejected submit with HTTP " + response.statusCode());
            }
            JsonNode accepted = json.readTree(response.body());
            String runId = accepted.path("runId").asText();
            String executionId = acceptedExecutionId(accepted);
            if (!runId.equals(dispatch.runId().toString())) {
                throw new RetryableRuntimeException("Runtime returned an invalid acceptance identity");
            }
            String replicaId = textOrNull(accepted, "replicaId");
            String replicaEndpoint = textOrNull(accepted, "replicaEndpoint");
            sticky.pinAfterAccept(dispatch.conversationId(), replicaId, replicaEndpoint, dispatch.runtimeEndpoint());
            try {
                // Accepted is the shared Java persistence-boundary validator:
                // blank/control values and identities over 255 UTF-16 units fail closed.
                return new Accepted(executionId);
            } catch (IllegalArgumentException invalidIdentity) {
                throw new RetryableRuntimeException("Runtime returned an invalid acceptance identity");
            }
        } catch (SubmitNotAcceptedException | SubmitRejectedException | RetryableRuntimeException failure) {
            throw failure;
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            if (dispatch.conversationId() != null) {
                sticky.clearForRebind(dispatch.conversationId());
            }
            throw new RetryableRuntimeException("Runtime submit failed", failure);
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            return null;
        }
        return value.asText();
    }

    /**
     * Accept the provider-neutral execution identity emitted by an admitted
     * host.  The legacy sessionId remains a wire compatibility fallback for
     * existing adapters; neither value is interpreted as a provider session.
     */
    private static String acceptedExecutionId(JsonNode accepted) {
        JsonNode neutral = accepted.get("executionId");
        if (neutral != null) {
            if (!neutral.isTextual()) {
                throw new RetryableRuntimeException("Runtime returned an invalid acceptance identity");
            }
            return neutral.textValue();
        }
        return accepted.path("sessionId").asText();
    }

    @Override
    public void cancel(RuntimeExecutionRequest dispatch, java.time.Instant requestedAt,
                       String reason, Duration timeout) {
        try {
            var body = json.createObjectNode()
                    .put("requestedAt", requestedAt.toString())
                    .put("reason", reason);
            URI endpoint = URI.create(dispatch.runtimeEndpoint())
                    .resolve("/runtime/v1/runs/" + dispatch.runId() + "/cancel");
            HttpRequest request = HttpRequest.newBuilder(endpoint)
                    .timeout(timeout)
                    .header("Authorization", "Bearer " + platformToken)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 202) {
                throw new RetryableRuntimeException("Runtime rejected cancellation with HTTP " + response.statusCode());
            }
        } catch (RetryableRuntimeException failure) {
            throw failure;
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new RetryableRuntimeException("Runtime cancellation failed", failure);
        }
    }



    public static final class RetryableRuntimeException extends RuntimeException {
        public RetryableRuntimeException(String message) { super(message); }
        public RetryableRuntimeException(String message, Throwable cause) { super(message, cause); }
    }
}
