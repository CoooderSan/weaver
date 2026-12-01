package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.ecochain.weaver.platform.application.invocation.InvocationKey;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Collections;

/** Strict bounded transport parsing, without canonical Agent-document restrictions on Run input. */
@Component
public final class InvocationRequestReader {
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(33)
                    .maxStringLength(MAX_BYTES).maxNumberLength(1000).build()).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.USE_BIG_INTEGER_FOR_INTS,
                    DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    public record RunRequest(JsonNode input, String idempotencyKey) {}

    public String binding(HttpServletRequest request) {
        JsonNode value = field(request, "invocationKey");
        if (!value.isTextual()) throw invalid();
        return InvocationKey.requireValid(value.textValue());
    }

    public RunRequest run(HttpServletRequest request) {
        var headers = Collections.list(request.getHeaders("Idempotency-Key"));
        if (headers.size() != 1 || headers.getFirst().isBlank() || headers.getFirst().length() > 255) throw invalid();
        return new RunRequest(field(request, "input"), headers.getFirst());
    }

    private JsonNode field(HttpServletRequest request, String name) {
        try {
            MediaType type = MediaType.parseMediaType(request.getContentType());
            if (!type.getType().equalsIgnoreCase("application") || !type.getSubtype().equalsIgnoreCase("json")
                    || type.getParameters().keySet().stream().anyMatch(key -> !key.equalsIgnoreCase("charset"))
                    || type.getCharset() != null && !StandardCharsets.UTF_8.equals(type.getCharset())
                    || request.getHeader("Content-Encoding") != null || request.getContentLengthLong() > MAX_BYTES) throw invalid();
            byte[] bytes = request.getInputStream().readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) throw invalid();
            String body = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            JsonNode root = JSON.readTree(body);
            if (root == null || !root.isObject() || root.size() != 1 || !root.has(name)) throw invalid();
            return root.get(name);
        } catch (java.io.IOException | IllegalArgumentException failure) {
            throw invalid();
        }
    }

    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Invalid invocation request"); }
}
