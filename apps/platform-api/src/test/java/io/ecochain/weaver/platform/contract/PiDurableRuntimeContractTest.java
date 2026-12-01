package io.ecochain.weaver.platform.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Cross-language contract guard.
 *
 * <p>The fixtures are produced by the isolated pi-durable host
 * (tools/pi-durable-host-admission, <code>smoke:contract</code>) and committed
 * here. They are the real bodies the adapter posts to Weaver, so this test fails
 * if the host's wire output drifts from what the control plane ingests.</p>
 */
class PiDurableRuntimeContractTest {
    private static final Path FIXTURES = Path.of("..", "..", "tests", "fixtures", "pi-durable-runtime");
    private static final Set<String> OUTCOMES = Set.of("succeeded", "failed", "cancelled");
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void acceptedIdentityIsAStableExecutionHandle() throws Exception {
        JsonNode accepted = read("run-accepted.json");
        UUID runId = UUID.fromString(accepted.path("runId").asText());
        assertThat(accepted.path("sessionId").asText()).isEqualTo("pi-durable-" + runId);
        assertThat(Instant.parse(accepted.path("acceptedAt").asText())).isNotNull();
    }

    @Test
    void eventsAreOrderedCorrelatedAndBounded() throws Exception {
        JsonNode accepted = read("run-accepted.json");
        String sessionId = accepted.path("sessionId").asText();
        UUID runId = UUID.fromString(accepted.path("runId").asText());

        JsonNode events = read("run-events.json");
        assertThat(events.isArray()).isTrue();
        assertThat(events.size()).isPositive();

        List<Long> cursors = new ArrayList<>();
        for (JsonNode event : events) {
            assertThat(event.path("runId").asText()).isEqualTo(runId.toString());
            assertThat(event.path("sessionId").asText()).isEqualTo(sessionId);
            String type = event.path("type").asText();
            assertThat(type).isNotBlank().hasSizeLessThanOrEqualTo(160);
            assertThat(Instant.parse(event.path("occurredAt").asText())).isNotNull();
            assertThat(event.path("payload").isObject()).isTrue();
            cursors.add(event.path("cursor").asLong());
        }
        assertThat(cursors).startsWith(0L);
        for (int index = 1; index < cursors.size(); index++) {
            assertThat(cursors.get(index)).as("cursor must strictly increase").isGreaterThan(cursors.get(index - 1));
        }
        assertThat(events.get(events.size() - 1).path("type").asText()).isIn("run.completed", "run.failed");
    }

    @Test
    void resultCarriesTheSameCorrelationAndATerminalOutcome() throws Exception {
        JsonNode accepted = read("run-accepted.json");
        JsonNode result = read("run-result.json");

        assertThat(result.path("runId").asText()).isEqualTo(accepted.path("runId").asText());
        assertThat(result.path("sessionId").asText()).isEqualTo(accepted.path("sessionId").asText());
        assertThat(result.path("outcome").asText()).isIn(OUTCOMES);
        assertThat(Instant.parse(result.path("completedAt").asText())).isNotNull();
        assertThat(result.path("artifacts").isArray()).isTrue();

        // Usage is optional, but when present it must be a complete, non-negative meter.
        JsonNode usage = result.path("usage");
        if (!usage.isMissingNode()) {
            assertThat(usage.path("inputTokens").asLong()).isGreaterThanOrEqualTo(0);
            assertThat(usage.path("outputTokens").asLong()).isGreaterThanOrEqualTo(0);
            if (usage.has("costUsd")) assertThat(usage.path("costUsd").asDouble()).isGreaterThanOrEqualTo(0);
            if (usage.has("modelId")) assertThat(usage.path("modelId").asText()).isNotBlank();
        }
    }

    @Test
    void submitFixtureMatchesTheAdapterContractWeaverSends() throws Exception {
        JsonNode submit = read("run-submit.json");
        for (String field : new String[]{"runId", "deploymentRevisionId", "agentVersionId"}) {
            assertThatCode(() -> UUID.fromString(submit.path(field).asText()))
                    .as("%s must be a UUID", field)
                    .doesNotThrowAnyException();
        }
        String digest = submit.path("artifact").path("digest").asText();
        assertThat(digest).matches("sha256:[a-f0-9]{64}");
        assertThat(submit.path("artifact").path("uri").asText()).isNotEmpty();
        assertThat(submit.path("artifact").path("manifest").isObject()).isTrue();
        assertThat(submit.path("input").isNull()).isFalse();
        assertThat(submit.path("callbackBaseUrl").asText()).matches("https?://.+");
        // Optional, but when present it must be a UUID: it selects durable storage.
        JsonNode conversationId = submit.path("conversationId");
        if (!conversationId.isMissingNode()) {
            assertThatCode(() -> UUID.fromString(conversationId.asText())).doesNotThrowAnyException();
        }
    }

    private JsonNode read(String name) throws Exception {
        Path path = FIXTURES.resolve(name);
        assertThat(Files.exists(path))
                .as("missing fixture %s; regenerate with tools/pi-durable-host-admission smoke:contract", path)
                .isTrue();
        return json.readTree(Files.readString(path));
    }
}
