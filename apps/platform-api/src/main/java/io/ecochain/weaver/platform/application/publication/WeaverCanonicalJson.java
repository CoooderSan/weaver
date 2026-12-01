package io.ecochain.weaver.platform.application.publication;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;

/**
 * Weaver's restricted data canonical format, shared with packages/agent-release.
 * Not RFC 8785. Not the fixed-field-order executable release manifest format.
 * Publication must retain these exact bytes rather than reserialize JSONB.
 */
public final class WeaverCanonicalJson {
    public static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final BigInteger MAX_INTEGER = BigInteger.valueOf(9007199254740991L);
    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder()
                    .maxNestingDepth(33).maxStringLength(MAX_BYTES).maxNameLength(MAX_BYTES).maxNumberLength(32).build())
            .build()).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    private WeaverCanonicalJson() {}

    public static String serialize(JsonNode value) {
        var writer = new Writer();
        writer.visit(value, 0);
        return writer.output.toString();
    }

    /** Strict canonical wire input, including duplicate-key and negative-zero rejection. */
    public static JsonNode parse(String text) {
        if (text == null || text.length() > MAX_BYTES
                || text.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) throw invalid("document-limit");
        final JsonNode value;
        try { value = JSON.readTree(text); }
        catch (IOException failure) { throw invalid("invalid-json"); }
        if (!serialize(value).equals(text)) throw invalid("noncanonical-document");
        return value;
    }

    public static String digest(JsonNode value) {
        try {
            byte[] bytes = serialize(value).getBytes(StandardCharsets.UTF_8);
            return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }

    private static IllegalArgumentException invalid(String code) {
        return new IllegalArgumentException(code);
    }

    private static final class Writer {
        private final StringBuilder output = new StringBuilder();
        private int bytes;
        private int nodes;

        private void append(String part) {
            bytes += part.getBytes(StandardCharsets.UTF_8).length;
            if (bytes > MAX_BYTES) throw invalid("document-limit");
            output.append(part);
        }

        private void string(String value) {
            if (value.length() > MAX_BYTES) throw invalid("document-limit");
            append("\"");
            // Java and JavaScript both order keys by UTF-16 code units, without normalization.
            for (int index = 0; index < value.length(); index++) {
                char character = value.charAt(index);
                switch (character) {
                    case '"' -> append("\\\"");
                    case '\\' -> append("\\\\");
                    case '\b' -> append("\\b");
                    case '\t' -> append("\\t");
                    case '\n' -> append("\\n");
                    case '\f' -> append("\\f");
                    case '\r' -> append("\\r");
                    default -> {
                        if (character < 0x20) append("\\u00" + HexFormat.of().toHexDigits((byte) character));
                        else if (Character.isHighSurrogate(character)) {
                            if (++index >= value.length() || !Character.isLowSurrogate(value.charAt(index)))
                                throw invalid("invalid-string");
                            append(value.substring(index - 1, index + 1));
                        } else if (Character.isLowSurrogate(character)) throw invalid("invalid-string");
                        else append(String.valueOf(character));
                    }
                }
            }
            append("\"");
        }

        private void visit(JsonNode value, int depth) {
            if (depth > 32 || ++nodes > 100_000) throw invalid("document-limit");
            if (value == null) throw invalid("invalid-json");
            if (value.isNull()) append("null");
            else if (value.isBoolean()) append(value.booleanValue() ? "true" : "false");
            else if (value.isIntegralNumber()) {
                BigInteger number = value.bigIntegerValue();
                if (number.abs().compareTo(MAX_INTEGER) > 0) throw invalid("invalid-number");
                append(number.toString());
            } else if (value.isNumber()) {
                final BigInteger number;
                if (value.isBigDecimal()) {
                    // Check compact decimals before expanding exponents into BigInteger.
                    BigDecimal decimal = value.decimalValue();
                    if (decimal.abs().compareTo(new BigDecimal(MAX_INTEGER)) > 0)
                        throw invalid("invalid-number");
                    if (decimal.signum() == 0) decimal = BigDecimal.ZERO;
                    else if (decimal.stripTrailingZeros().scale() > 0) throw invalid("invalid-number");
                    try { number = decimal.toBigIntegerExact(); }
                    catch (ArithmeticException failure) { throw invalid("invalid-number"); }
                } else {
                    double floating = value.doubleValue();
                    if (!Double.isFinite(floating) || floating != Math.rint(floating)
                            || Double.doubleToRawLongBits(floating) == Double.doubleToRawLongBits(-0.0)
                            || Math.abs(floating) > 9007199254740991L) throw invalid("invalid-number");
                    number = BigInteger.valueOf((long) floating);
                }
                if (number.abs().compareTo(MAX_INTEGER) > 0) throw invalid("invalid-number");
                append(number.toString());
            }
            else if (value.isTextual()) string(value.textValue());
            else if (value.isArray()) {
                if (value.size() > 100_000) throw invalid("document-limit");
                append("[");
                for (int index = 0; index < value.size(); index++) {
                    if (index > 0) append(",");
                    visit(value.get(index), depth + 1);
                }
                append("]");
            } else if (value.isObject()) {
                if (value.size() > 100_000) throw invalid("document-limit");
                var keys = new ArrayList<String>(value.size());
                value.fieldNames().forEachRemaining(keys::add);
                keys.sort(String::compareTo);
                append("{");
                for (int index = 0; index < keys.size(); index++) {
                    if (index > 0) append(",");
                    String key = keys.get(index);
                    string(key);
                    append(":");
                    visit(value.get(key), depth + 1);
                }
                append("}");
            } else throw invalid("invalid-json");
        }
    }
}
