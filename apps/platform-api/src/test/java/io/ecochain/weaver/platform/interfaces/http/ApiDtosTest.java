package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ApiDtosTest {
    private final ObjectMapper json = JsonMapper.builder().addModule(new JavaTimeModule()).build();

    @Test
    void omitsAbsentOptionalRunResultFieldsInsteadOfSerializingExplicitNulls() {
        var result = new ApiDtos.RunResult(
                UUID.fromString("018e4ca7-79c2-7f01-b7a1-4df8ae61c2cb"),
                "session-001",
                "succeeded",
                Instant.parse("2026-09-05T00:00:00Z"),
                null,
                null,
                List.of(),
                null);

        var document = json.valueToTree(result);

        assertThat(document.has("summary")).isFalse();
        assertThat(document.has("output")).isFalse();
    }
}
