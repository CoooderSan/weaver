package io.ecochain.weaver.platform.application.publication;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WeaverCanonicalJsonTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void rejectsCompactExtremeExponentsBeforeIntegerExpansion() {
        // Exponents near int scale limits remain tiny inputs; never expand their powers of ten.
        for (String value : new String[] {"1E+2147483647", "-1E+2147483647", "1E-2147483647",
                "-1E-2147483647"}) {
            assertThatThrownBy(() -> WeaverCanonicalJson.serialize(
                    JsonNodeFactory.instance.numberNode(new BigDecimal(value))))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("invalid-number");
        }
        for (String value : new String[] {"0E+2147483647", "0E-2147483647"}) {
            assertThat(WeaverCanonicalJson.serialize(JsonNodeFactory.instance.numberNode(new BigDecimal(value))))
                    .isEqualTo("0");
        }
    }

    @Test
    void normalizesSemanticIntegersButKeepsCanonicalWireStrict() throws Exception {
        Path fixture = Path.of(System.getProperty("basedir", ".")).toAbsolutePath()
                .resolve("../../packages/agent-release/test/canonical-golden.json").normalize();
        for (JsonNode vector : JSON.readTree(Files.readString(fixture)).required("integerNormalization")) {
            String wire = vector.required("wire").asText();
            assertThat(WeaverCanonicalJson.serialize(JSON.readTree(wire))).isEqualTo(vector.required("canonical").asText());
            assertThatThrownBy(() -> WeaverCanonicalJson.parse(wire)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(WeaverCanonicalJson.serialize(JsonNodeFactory.instance.numberNode(new BigDecimal("1.00")))).isEqualTo("1");
        for (JsonNode value : new JsonNode[] {JsonNodeFactory.instance.numberNode(1.5),
                JsonNodeFactory.instance.numberNode(Double.POSITIVE_INFINITY),
                JsonNodeFactory.instance.numberNode(9007199254740992.0),
                JsonNodeFactory.instance.numberNode(new BigDecimal("1.00000000000000000001")),
                JsonNodeFactory.instance.numberNode(new BigDecimal("9007199254740992.0"))}) {
            assertThatThrownBy(() -> WeaverCanonicalJson.serialize(value)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void roundtripsKeysAboveJacksonDefaultNameLimitWithinDocumentBudget() {
        var value = JSON.createObjectNode().put("a".repeat(50_001), 1);
        String canonical = WeaverCanonicalJson.serialize(value);
        assertThat(canonical.length()).isEqualTo(50_007);
        assertThat(WeaverCanonicalJson.parse(canonical)).isEqualTo(value);
    }

    @Test
    void consumesTheSameCheckedInGoldenVectorAsNode() throws Exception {
        Path base = Path.of(System.getProperty("basedir", ".")).toAbsolutePath();
        Path fixture = base.resolve("../../packages/agent-release/test/canonical-golden.json").normalize();
        JsonNode vector = JSON.readTree(Files.readString(fixture)).required("data");
        assertThat(WeaverCanonicalJson.serialize(vector.required("value"))).isEqualTo(vector.required("canonical").asText());
        assertThat(WeaverCanonicalJson.digest(vector.required("value"))).isEqualTo(vector.required("digest").asText());
        assertThat(WeaverCanonicalJson.parse(vector.required("canonical").asText())).isEqualTo(vector.required("value"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"a\":1,\"a\":2}", "{ \"a\":1}", "{\"b\":1,\"a\":2}", "1e0", "1.0", "-0",
            "9007199254740992", "-9007199254740992", "\"\\u0061\"", "\"\\ud800\"", "true false", "", "null junk"})
    void rejectsNoncanonicalOrUnsupportedWireValues(String text) {
        assertThatThrownBy(() -> WeaverCanonicalJson.parse(text)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void matchesJavascriptEscapingAndUtf16KeyOrder() {
        var object = JSON.createObjectNode();
        object.put("\ue000", "last");
        object.put("😀", "first");
        object.put("a", "\u0000\b\t\n\f\r\"\\/中文\u2028");
        assertThat(WeaverCanonicalJson.serialize(object))
                .isEqualTo("{\"a\":\"\\u0000\\b\\t\\n\\f\\r\\\"\\\\/中文\u2028\",\"😀\":\"first\",\"\ue000\":\"last\"}");
    }

    @Test
    void acceptsSafeIntegerExtremesButRejectsNonJsonNodesAndMalformedStrings() {
        for (String text : new String[] {"9007199254740991", "-9007199254740991", "0", "null", "false", "[]", "{}"})
            assertThat(WeaverCanonicalJson.serialize(WeaverCanonicalJson.parse(text))).isEqualTo(text);
        for (JsonNode value : new JsonNode[] {JsonNodeFactory.instance.numberNode(Double.NaN),
                JsonNodeFactory.instance.numberNode(-0.0), JsonNodeFactory.instance.textNode("\ud800"),
                JsonNodeFactory.instance.textNode("\udc00"), JsonNodeFactory.instance.binaryNode(new byte[] {1}),
                JsonNodeFactory.instance.pojoNode(new Object()), JsonNodeFactory.instance.missingNode()}) {
            assertThatThrownBy(() -> WeaverCanonicalJson.serialize(value)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> WeaverCanonicalJson.serialize(JSON.createObjectNode().put("\ud800", 1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void boundsUtf8BytesDepthAndNodeCount() {
        assertThatThrownBy(() -> WeaverCanonicalJson.serialize(JsonNodeFactory.instance.textNode("中".repeat(1_400_000))))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("document-limit");
        JsonNode nested = JSON.nullNode();
        for (int depth = 0; depth < 33; depth++) nested = JSON.createArrayNode().add(nested);
        JsonNode tooDeep = nested;
        assertThatThrownBy(() -> WeaverCanonicalJson.serialize(tooDeep)).isInstanceOf(IllegalArgumentException.class);
        var many = JSON.createArrayNode();
        for (int index = 0; index < 100_000; index++) many.addNull();
        assertThatThrownBy(() -> WeaverCanonicalJson.serialize(many)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WeaverCanonicalJson.parse(" ".repeat(WeaverCanonicalJson.MAX_BYTES + 1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void parserDoesNotExposePrivatePayloadInErrorMessages() {
        assertThatThrownBy(() -> WeaverCanonicalJson.parse("{\"private-token-value\":"))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("invalid-json").hasNoCause();
    }
}
