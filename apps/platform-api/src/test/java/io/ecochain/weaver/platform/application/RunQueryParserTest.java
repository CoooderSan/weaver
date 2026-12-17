package io.ecochain.weaver.platform.application;

import io.ecochain.weaver.platform.domain.model.RunSummary;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class RunQueryParserTest {
    @Test
    void normalizesCursorFiltersAndRejectsMalformedOrMismatchedCursor() {
        UUID id = UUID.randomUUID();
        Map<String,String> filters = Map.of("agentId",id.toString().toUpperCase(),
                "createdAfter","2026-01-01T08:00:00+08:00","status","queued");
        var query = RunQueryParser.parse(filters);
        var last = new RunSummary(id,id,"agent",id,"v1",id,"deployment",id,1,id,"runtime","queued",null,
                Instant.parse("2026-01-02T00:00:00.123456Z"),Instant.parse("2026-01-02T00:00:00Z"));
        String cursor = RunQueryParser.nextCursor(query,last);
        var normalized = new HashMap<>(filters);
        normalized.put("agentId",id.toString());
        normalized.put("createdAfter","2026-01-01T00:00:00Z");
        normalized.put("cursor",cursor);
        normalized.put("limit","100");
        assertThat(RunQueryParser.parse(normalized).position().createdAt()).isEqualTo(last.createdAt());
        normalized.put("status","failed");
        assertThatThrownBy(() -> RunQueryParser.parse(normalized)).isInstanceOf(IllegalArgumentException.class);
        for (String bad : new String[]{"", "%bad", "a".repeat(2049), "MQ"}) {
            assertThatThrownBy(() -> RunQueryParser.parse(Map.of("cursor",bad))).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void rejectsInvalidBoundsDatesIdsAndUnknownFiltersWithoutEchoingInput() {
        for (Map<String,String> invalid : java.util.List.of(
                Map.of("limit","0"), Map.of("limit","101"), Map.of("limit","secret"),
                Map.of("status","QUEUED"),Map.of("runId","1-1-1-1-1"),
                Map.of("createdAfter","secret"),Map.of("createdAfter","2026-01-02T00:00:00Z",
                        "createdBefore","2026-01-01T00:00:00Z"),Map.of("owner","secret"))) {
            assertThatThrownBy(() -> RunQueryParser.parse(invalid))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining("secret");
        }
        assertThat(RunQueryParser.parse(Map.of()).limit()).isEqualTo(25);
    }
}
