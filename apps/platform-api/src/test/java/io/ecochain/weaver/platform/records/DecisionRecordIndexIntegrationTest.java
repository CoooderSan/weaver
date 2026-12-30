package io.ecochain.weaver.platform.records;

import io.ecochain.weaver.platform.records.DecisionRecordStore.IndexEntry;
import io.ecochain.weaver.platform.support.PostgresTestSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static io.ecochain.weaver.platform.records.RecordEvent.*;
import static org.assertj.core.api.Assertions.assertThat;

@EnabledIf("available")
@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ContextConfiguration(classes = JdbcDecisionRecords.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class DecisionRecordIndexIntegrationTest {
    static boolean available() { return PostgresTestSupport.available(); }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        PostgresTestSupport.register(properties);
    }

    @Autowired JdbcDecisionRecords store;
    @Autowired JdbcTemplate jdbc;

    @Test
    void fullPagesPreserveOrderAndNewerEventsRequireAFreshRead() throws Exception {
        String system = UUID.randomUUID().toString();
        var service = new DecisionRecordService(store, system);
        assertThat(jdbc.update("""
                INSERT INTO dsp_record(system_id, record_id, input_text)
                SELECT ?, 'r' || lpad(i::text, 4, '0'), repeat('x', 2048)
                FROM generate_series(1, 4800) AS s(i)
                """, system)).isEqualTo(4800);
        assertThat(jdbc.update("""
                INSERT INTO dsp_record_event(system_id, record_id, event_key, kind, content)
                SELECT ?, 'r' || lpad(i::text, 4, '0'),
                       CASE WHEN i % 3 = 0 THEN 'review' ELSE 'note' END, 'evidence', repeat('y', 512)
                FROM generate_series(1, 4800) AS s(i)
                """, system)).isEqualTo(4800);
        Map<String, String> params = Map.of("limit", "100");
        for (int page = 0; page < 48; page++) {
            var result = service.index(params);
            assertThat(result.items()).hasSize(100);
            assertThat(result.hasMore()).isEqualTo(page < 47);
            for (int pos = 0; pos < 100; pos++) {
                String id = String.format(Locale.ROOT, "r%04d", 100 * page + pos + 1);
                assertThat(result.items().get(pos)).isEqualTo(new IndexEntry(id, 1, 0, 0, 0, 0, 1));
            }
            params = Map.of("limit", "100", "after", result.items().getLast().id());
            if (page == 0) {
                // A new record behind the cursor and a change to an earlier page only appear on a new pass.
                store.create(system, "r0000", "later", null, null);
                store.append(system, "r0001", new RecordEvent("later", null, new Evidence(null, "note")));
            }
        }
        assertThat(service.index(Map.of("limit", "2")).items()).containsExactly(
                new IndexEntry("r0000", 0, 0, 0, 0, 0, 0), new IndexEntry("r0001", 2, 0, 0, 0, 0, 2));
        params = Map.of("limit", "100", "evidenceKey", "review");
        for (int page = 0; page < 16; page++) {
            var result = service.index(params);
            assertThat(result.items()).hasSize(100);
            assertThat(result.hasMore()).isEqualTo(page < 15);
            for (int pos = 0; pos < 100; pos++) {
                String id = String.format(Locale.ROOT, "r%04d", 3 * (100 * page + pos + 1));
                assertThat(result.items().get(pos).id()).isEqualTo(id);
            }
            params = Map.of("limit", "100", "evidenceKey", "review", "after", result.items().getLast().id());
        }
    }

    @Test
    void postgresPaginatesScopedIdsBeforeCountingAllEventKinds() throws Exception {
        String system = UUID.randomUUID().toString();
        String other = UUID.randomUUID().toString();
        var service = new DecisionRecordService(store, system);
        for (String id : List.of("🧪", "", "mixed", "empty", "a")) {
            store.create(system, id, "input", null, null);
        }
        store.create(other, "empty", "other input", null, null);
        var evidence = new RecordEvent("key", null, new Evidence(null, "note"));
        store.append(other, "empty", evidence);
        store.append(system, "a", new RecordEvent("key", null, new Adoption("direct", null)));
        store.append(system, "🧪", evidence);
        store.append(system, "", new RecordEvent("KEY", null, new Evidence(null, "note")));
        store.append(system, "mixed", new RecordEvent("report", null, new CalculationReport("r", "v",
                new Original("raw"), List.of(new Candidate("x", "1", true), new Candidate("y", "2", false)))));
        store.append(system, "mixed", new RecordEvent("pick", null, new Adoption("choose", new CandidateRef("r", "x", "v"))));
        store.append(system, "mixed", new RecordEvent("seen", null, new Actual("pick", "first")));
        store.append(system, "mixed", new RecordEvent("amend", null, new Correction("seen", "second")));
        store.append(system, "mixed", evidence);
        store.append(system, "mixed", new RecordEvent("more", null, new Evidence("amend", "note")));
        store.append(system, "mixed", evidence);

        var mixed = new IndexEntry("mixed", 6, 1, 1, 1, 1, 2);
        var first = service.index(Map.of("limit", "3"));
        assertThat(first.items()).containsExactly(new IndexEntry("a", 1, 0, 1, 0, 0, 0),
                new IndexEntry("empty", 0, 0, 0, 0, 0, 0), mixed);
        assertThat(first.hasMore()).isTrue();
        var last = service.index(Map.of("after", first.items().getLast().id(), "limit", "2"));
        assertThat(last.items()).extracting(IndexEntry::id).containsExactly("", "🧪");
        assertThat(last.hasMore()).isFalse();
        var filtered = service.index(Map.of("evidenceKey", "key", "limit", "1"));
        assertThat(filtered.items()).containsExactly(mixed);
        assertThat(filtered.hasMore()).isTrue();
        var tail = service.index(Map.of("evidenceKey", "key", "limit", "1", "after", "mixed"));
        assertThat(tail.items()).containsExactly(new IndexEntry("🧪", 1, 0, 0, 0, 0, 1));
        assertThat(tail.hasMore()).isFalse();
        assertThat(service.index(Map.of("after", "🧪")).items()).isEmpty();
    }
}
