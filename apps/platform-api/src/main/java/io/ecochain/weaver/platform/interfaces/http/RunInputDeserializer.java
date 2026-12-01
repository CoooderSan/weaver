package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.NullNode;
import io.ecochain.weaver.platform.infrastructure.json.RunInputJson;
import java.io.IOException;

/** Field-local precision fix; retains the UUID endpoint's surrounding HTTP/parser policy. */
public final class RunInputDeserializer extends JsonDeserializer<JsonNode> {
    @Override
    public JsonNode deserialize(JsonParser parser, DeserializationContext context) throws IOException {
        return RunInputJson.reader((ObjectMapper) parser.getCodec()).readTree(parser);
    }

    @Override
    public JsonNode getNullValue(DeserializationContext context) { return NullNode.instance; }

    @Override
    public JsonNode getAbsentValue(DeserializationContext context) { return null; }
}
