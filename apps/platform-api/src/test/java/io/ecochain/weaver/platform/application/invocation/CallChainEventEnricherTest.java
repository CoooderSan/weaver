package io.ecochain.weaver.platform.application.invocation;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.domain.model.RunEvent;
import io.ecochain.weaver.platform.domain.repository.RunCallerEvidenceRepository;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CallChainEventEnricherTest {
    private final ObjectMapper json = new ObjectMapper();
    private final RunCallerEvidenceRepository evidence = mock(RunCallerEvidenceRepository.class);
    private final CallChainEventEnricher enricher = new CallChainEventEnricher(evidence, json);

    /**
     * run.started 应合并非密 caller；其他事件类型保持原样
     */
    @Test
    void mergesCallerIntoRunStartedOnly() throws Exception {
        UUID runId = UUID.randomUUID();
        String caller = """
                {"schemaVersion":"weaver.run-caller.v1","deploymentId":"%s","invocationKey":"report-test","actorSubject":"local-user","entry":"by-key"}
                """.formatted(UUID.randomUUID()).trim();
        when(evidence.find(runId)).thenReturn(Optional.of(caller));

        RunEvent started = new RunEvent(runId, "pi-durable-1", 0, "run.started", Instant.parse("2026-09-05T00:00:00Z"),
                "{\"status\":\"running\",\"authorizationScope\":{\"schemaVersion\":\"weaver.tool-authorization-scope.v1\"}}");
        RunEvent enriched = enricher.enrich(runId, started);
        assertThat(json.readTree(enriched.payloadJson()).path("caller").path("invocationKey").asText())
                .isEqualTo("report-test");
        assertThat(json.readTree(enriched.payloadJson()).path("authorizationScope").path("schemaVersion").asText())
                .isEqualTo("weaver.tool-authorization-scope.v1");
        assertThat(enriched.payloadJson()).doesNotContain("Bearer", "secret", "password");

        RunEvent other = new RunEvent(runId, "pi-durable-1", 1, "tool.call.completed", Instant.parse("2026-09-05T00:00:01Z"),
                "{\"decision\":\"allow\"}");
        assertThat(enricher.enrich(runId, other)).isSameAs(other);
    }

    /**
     * 平台证据优先覆盖宿主自带 caller；缺失证据时原样返回
     */
    @Test
    void platformCallerWinsOverHostAndSkipsMissingEvidence() throws Exception {
        UUID runId = UUID.randomUUID();
        String platform = """
                {"schemaVersion":"weaver.run-caller.v1","deploymentId":"%s","invocationKey":"platform-key","actorSubject":"a","entry":"by-id"}
                """.formatted(runId).trim();
        when(evidence.find(runId)).thenReturn(Optional.of(platform));
        RunEvent withCaller = new RunEvent(runId, "s", 0, "run.started", Instant.parse("2026-09-05T00:00:00Z"),
                "{\"caller\":{\"entry\":\"host\",\"invocationKey\":\"host-key\"}}");
        RunEvent enriched = enricher.enrich(runId, withCaller);
        assertThat(json.readTree(enriched.payloadJson()).path("caller").path("entry").asText())
                .isEqualTo("by-id");
        assertThat(json.readTree(enriched.payloadJson()).path("caller").path("invocationKey").asText())
                .isEqualTo("platform-key");

        UUID other = UUID.randomUUID();
        when(evidence.find(other)).thenReturn(Optional.empty());
        RunEvent plain = new RunEvent(other, "s", 0, "run.started", Instant.parse("2026-09-05T00:00:00Z"), "{}");
        assertThat(enricher.enrich(other, plain)).isSameAs(plain);
    }
}
