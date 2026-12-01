package io.ecochain.weaver.platform.interfaces.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.validation.Validation;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * The result callback is part of the runtime contract, so a metering runtime must be able to
 * report usage. Rejecting the field made every metered run fail with a 400 after it had already
 * completed, which the deterministic smokes never caught.
 */
class RuntimeCallbackUsageTest {
    private final RuntimeCallbackRequestReader reader =
            new RuntimeCallbackRequestReader(Validation.buildDefaultValidatorFactory().getValidator());

    @Test
    void acceptsUsageReportedByAMeteringRuntime() {
        var request = callback("""
                {"runId":"018e4ca7-79c2-7f01-b7a1-4df8ae61c2cb","sessionId":"pi-durable-1",
                 "outcome":"succeeded","completedAt":"2026-10-21T00:00:00Z",
                 "summary":"done","output":"hi","artifacts":[],
                 "usage":{"inputTokens":166,"outputTokens":6,"cacheReadTokens":512,
                          "cacheWriteTokens":0,"totalTokens":684,"costUsd":0.00006,
                          "modelId":"deepseek-flash"}}
                """);

        assertThat(reader.result(request).value().usage().path("totalTokens").asLong()).isEqualTo(684);
    }

    @Test
    void acceptsAResultWithoutUsageBecauseNotMeteredIsNotZero() {
        var request = callback("""
                {"runId":"018e4ca7-79c2-7f01-b7a1-4df8ae61c2cb","sessionId":"pi-durable-1",
                 "outcome":"succeeded","completedAt":"2026-10-21T00:00:00Z","artifacts":[]}
                """);

        assertThat(reader.result(request).value().usage()).isNull();
    }

    @Test
    void stillFailsClosedOnMalformedUsage() {
        assertInvalid("""
                {"runId":"018e4ca7-79c2-7f01-b7a1-4df8ae61c2cb","sessionId":"pi-durable-1",
                 "outcome":"succeeded","completedAt":"2026-10-21T00:00:00Z","artifacts":[],
                 "usage":{"inputTokens":-1,"outputTokens":6}}
                """);
        assertInvalid("""
                {"runId":"018e4ca7-79c2-7f01-b7a1-4df8ae61c2cb","sessionId":"pi-durable-1",
                 "outcome":"succeeded","completedAt":"2026-10-21T00:00:00Z","artifacts":[],
                 "usage":{"inputTokens":1,"outputTokens":2,"unknownField":3}}
                """);
        assertInvalid("""
                {"runId":"018e4ca7-79c2-7f01-b7a1-4df8ae61c2cb","sessionId":"pi-durable-1",
                 "outcome":"succeeded","completedAt":"2026-10-21T00:00:00Z","artifacts":[],
                 "usage":{"outputTokens":2}}
                """);
    }

    private void assertInvalid(String body) {
        MockHttpServletRequest request = callback(body);
        assertThatThrownBy(() -> reader.result(request)).isInstanceOf(IllegalArgumentException.class);
    }

    private static MockHttpServletRequest callback(String body) {
        var request = new MockHttpServletRequest("POST", "/internal/v1/runs/x/result");
        request.setContentType("application/json");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        return request;
    }
}
