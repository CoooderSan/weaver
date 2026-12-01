package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.ecochain.weaver.platform.application.publication.AgentAdmissionProtocol;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Validator;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;

import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.net.URI;
import java.util.List;
import java.util.Set;

/** Strict callback parsing that preserves every JSON number before computing retry identity. */
@Component
final class RuntimeCallbackRequestReader {
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(33)
                    .maxStringLength(MAX_BYTES).maxNumberLength(1000).build()).build())
            .findAndAddModules()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.USE_BIG_INTEGER_FOR_INTS,
                    DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

    private static final String RUN_ID = "runId";
    private static final String SESSION_ID = "sessionId";
    private static final String OUTCOME = "outcome";
    private static final String COMPLETED_AT = "completedAt";
    private static final String ARTIFACTS = "artifacts";
    private static final String INPUT_TOKENS = "inputTokens";
    private static final String OUTPUT_TOKENS = "outputTokens";

    private final Validator validator;

    RuntimeCallbackRequestReader(Validator validator) {
        this.validator = validator;
    }

    CallbackRequest<ApiDtos.RunEventBatch> events(HttpServletRequest request) {
        return read(request, ApiDtos.RunEventBatch.class);
    }

    CallbackRequest<ApiDtos.RunResult> result(HttpServletRequest request) {
        return read(request, ApiDtos.RunResult.class);
    }

    private <T> CallbackRequest<T> read(HttpServletRequest request, Class<T> type) {
        try {
            MediaType mediaType = MediaType.parseMediaType(request.getContentType());
            if (!isJson(mediaType) || request.getHeader("Content-Encoding") != null
                    || request.getContentLengthLong() > MAX_BYTES) {
                throw invalid();
            }
            byte[] bytes = request.getInputStream().readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) throw invalid();
            String body = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
            JsonNode document = JSON.readTree(body);
            if (document == null || !document.isObject()) throw invalid();
            validateShape(document, type);
            T value = JSON.treeToValue(document, type);
            if (!validator.validate(value).isEmpty()) throw invalid();
            return new CallbackRequest<>(value, document);
        } catch (java.io.IOException | IllegalArgumentException failure) {
            throw invalid();
        }
    }

    private static boolean isJson(MediaType type) {
        return type.getType().equalsIgnoreCase("application")
                && (type.getSubtype().equalsIgnoreCase("json")
                || type.getSubtype().toLowerCase(java.util.Locale.ROOT).endsWith("+json"))
                && type.getParameters().keySet().stream().allMatch(name -> name.equalsIgnoreCase("charset"))
                && (type.getCharset() == null || StandardCharsets.UTF_8.equals(type.getCharset()));
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("invalid Runtime callback request");
    }

    private static void validateShape(JsonNode document, Class<?> type) {
        if (type == ApiDtos.RunEventBatch.class) {
            AgentAdmissionProtocol.fields(document, "events");
            JsonNode events = document.get("events");
            if (!events.isArray() || events.size() > 1000) throw invalid();
            for (JsonNode event : events) {
                AgentAdmissionProtocol.fields(event, "runId", "sessionId", "cursor", "type",
                        "occurredAt", "payload");
                if (!event.get("runId").isTextual()
                        || !event.get("sessionId").isTextual() || event.get("sessionId").textValue().length() > 255
                        || !event.get("cursor").isIntegralNumber() || event.get("cursor").longValue() < 0
                        || !event.get("type").isTextual() || event.get("type").textValue().length() > 160
                        || !event.get("occurredAt").isTextual() || !event.get("payload").isObject()) throw invalid();
            }
            return;
        }
        if (type == ApiDtos.RunResult.class) {
            validateRunResult(document);
        }
    }

    /** Result shape: the contract's optional usage and artifacts, still fail-closed. */
    private static void validateRunResult(JsonNode document) {
            fields(document, Set.of(RUN_ID, SESSION_ID, OUTCOME, COMPLETED_AT, "summary", "output",
                            ARTIFACTS, "usage"),
                    Set.of(RUN_ID, SESSION_ID, OUTCOME, COMPLETED_AT, ARTIFACTS));
            usage(document.get("usage"));
            JsonNode session = document.get(SESSION_ID);
            JsonNode outcome = document.get(OUTCOME);
            JsonNode summary = document.get("summary");
            JsonNode artifacts = document.get(ARTIFACTS);
            if (!document.get(RUN_ID).isTextual() || !session.isTextual() || session.textValue().length() > 255
                    || !outcome.isTextual() || !Set.of("succeeded", "failed", "cancelled").contains(outcome.textValue())
                    || !document.get(COMPLETED_AT).isTextual()
                    || (summary != null && (!summary.isTextual() || summary.textValue().length() > 10000))
                    || !artifacts.isArray()) throw invalid();
            for (JsonNode artifact : artifacts) {
                fields(artifact, Set.of("name", "uri", "mediaType", "digest"), Set.of("name", "uri"));
                JsonNode mediaType = artifact.get("mediaType");
                JsonNode digest = artifact.get("digest");
                if (!artifact.get("name").isTextual() || artifact.get("name").textValue().isEmpty()
                        || artifact.get("name").textValue().length() > 255
                        || !artifact.get("uri").isTextual() || artifact.get("uri").textValue().length() > 2048
                        || !isAbsoluteUri(artifact.get("uri").textValue())
                        || (mediaType != null && (!mediaType.isTextual()
                        || mediaType.textValue().length() > 255))
                        || (digest != null && (!digest.isTextual()
                        || !digest.textValue().matches("sha256:[a-f0-9]{64}")))) throw invalid();
            }
    }

    /**
     * Optional per-Run model usage. It is part of the contract, so a metering runtime must not
     * be rejected for reporting it; a malformed block still fails closed.
     */
    private static void usage(JsonNode usage) {
        if (usage == null) return;
        fields(usage, Set.of(INPUT_TOKENS, OUTPUT_TOKENS, "cacheReadTokens", "cacheWriteTokens",
                "totalTokens", "costUsd", "modelId"), Set.of(INPUT_TOKENS, OUTPUT_TOKENS));
        for (String counter : List.of(INPUT_TOKENS, OUTPUT_TOKENS, "cacheReadTokens", "cacheWriteTokens",
                "totalTokens")) {
            JsonNode value = usage.get(counter);
            if (value != null && (!value.isIntegralNumber() || value.longValue() < 0)) throw invalid();
        }
        JsonNode cost = usage.get("costUsd");
        if (cost != null && (!cost.isNumber() || cost.doubleValue() < 0)) throw invalid();
        JsonNode modelId = usage.get("modelId");
        if (modelId != null && (!modelId.isTextual() || modelId.textValue().isBlank()
                || modelId.textValue().length() > 160)) throw invalid();
    }

    private static void fields(JsonNode node, Set<String> allowed, Set<String> required) {
        if (node == null || !node.isObject()) throw invalid();
        node.fieldNames().forEachRemaining(name -> { if (!allowed.contains(name)) throw invalid(); });
        for (String name : required) if (!node.has(name)) throw invalid();
    }

    private static boolean isAbsoluteUri(String value) {
        try { return URI.create(value).isAbsolute(); }
        catch (IllegalArgumentException invalid) { return false; }
    }

    record CallbackRequest<T>(T value, JsonNode document) {}
}
