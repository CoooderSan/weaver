package io.ecochain.weaver.platform.infrastructure.json;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;

/** Numeric identity for Run input only; never changes the shared mapper or historical data. */
public final class RunInputJson {
    private RunInputJson() {}

    public static ObjectReader reader(ObjectMapper mapper) {
        return mapper.readerFor(JsonNode.class).with(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS,
                DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    }
}
