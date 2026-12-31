package io.ecochain.weaver.platform.records;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

import static io.ecochain.weaver.platform.records.DecisionRecord.SelectionStatus.*;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DecisionRecordServiceTest {
    private static final String INPUT = "  {\"n\":1.00}\r\n";
    private static final String ORIGINAL = " 报告\t原文\r\n";
    private static final Map<String, String> CREATE = Map.of("id", "D", "input", INPUT);
    private static final Map<String, String> FIRST = Map.of("calculationId", "R1", "candidateId", "B", "modelVersion", "v1");
    private static final Map<String, String> SECOND = Map.of("calculationId", "R2", "candidateId", "B", "modelVersion", "v2");

    @Test
    void retainsEvidenceAndResolvesExplicitSelectionAcrossRuns() throws Exception {
        var store = new InMemoryDecisionRecords();
        var api = new DecisionRecordService(store, "S");
        var created = api.create(CREATE);
        assertTrue(created.input().equals(INPUT) && created.runId() == null && created.events().isEmpty());
        assertTrue(created.selectionStatus() == NONE && created.effectiveSelectionId() == null);
        assertThrows(IllegalStateException.class, () -> api.create(CREATE));

        var one = Map.of("key", "one", "runId", "run-1", "kind", "report", "payload", Map.of(
                "calculationId", "R1", "modelVersion", "v1", "source", Map.of("content", ORIGINAL),
                "candidates", List.of(candidate("B", true))));
        var two = event("two", "report", Map.of("calculationId", "R2", "modelVersion", "v2",
                "source", Map.of("digest", "c".repeat(64)), "candidates", List.of(candidate("A", true), candidate("B", false))));
        var inserted = api.append("D", one);
        var replay = api.append("D", one);
        assertTrue(inserted.appended() && !replay.appended());
        api.append("D", two);
        checkUnknown(api, NONE);

        var root = event("root", "adoption", Map.of("decision", "initial", "candidate", FIRST));
        var revised = event("new", "adoption", Map.of("decision", "revised", "candidate", SECOND,
                "supersedesSelectionId", "root"));
        api.append("D", revised);
        checkUnknown(api, CONFLICT);
        api.append("D", root);
        var actual = event("actual", "actual", Map.of("adoptionKey", "root", "result", "a1"));
        var fix = event("fix", "correction", Map.of("correctsKey", "actual", "result", "a2"));
        var evidence = event("note", "evidence", Map.of("referenceKey", "fix", "content", " note\n"));
        for (var item : List.of(actual, fix, evidence)) assertTrue(api.append("D", item).appended());
        assertTrue(!api.append("D", actual).appended());
        assertThrows(IllegalStateException.class, () -> api.append("D",
                event("actual", "actual", Map.of("adoptionKey", "new", "result", "a1"))));
        assertThrows(IllegalStateException.class, () -> api.append("D", event("two-again", "report", two.get("payload"))));

        var view = api.read("D");
        assertTrue(view.events().size() == 7 && view.selectionStatus() == EFFECTIVE && view.effectiveSelectionId().equals("new"));
        assertTrue(view.events().getFirst().runId().equals("run-1"));
        assertTrue(((RecordEvent.CalculationReport) view.events().getFirst().payload()).source().equals(new RecordEvent.Original(ORIGINAL)));
        assertTrue(view.candidatesWithoutOriginal().equals(List.of(new RecordEvent.CandidateRef("R2", "A", "v2"),
                new RecordEvent.CandidateRef("R2", "B", "v2"))));
        assertTrue(view.events().get(4).payload().equals(new RecordEvent.Actual("root", "a1")));
        assertTrue(view.events().get(5).payload().equals(new RecordEvent.Correction("actual", "a2")));
        assertTrue(view.events().getLast().payload().equals(new RecordEvent.Evidence("fix", " note\n")));
        var found = api.find(Map.of("calculationId", "R2", "candidateId", "B", "modelVersion", "v2",
                "recommended", "false", "adopted", "true"));
        assertTrue(found.equals(List.of(view)));
        assertTrue(api.find(Map.of("calculationId", "R1", "candidateId", "B", "modelVersion", "v2")).isEmpty());
        assertTrue(api.find(Map.of("candidateId", "B", "recommended", "true", "adopted", "true")).isEmpty());
        assertTrue(api.find(Map.of("calculationId", "R1", "adopted", "false")).equals(found));
        assertTrue(new DecisionRecordService(store, "T").find(Map.of()).isEmpty());
        api.append("D", event("unlinked", "adoption", Map.of("decision", "independent")));
        checkUnknown(api, CONFLICT);
        assertTrue(api.read("D").events().size() == 8);
    }

    @Test
    void scopeAndDirectChoice() throws Exception {
        var store = new InMemoryDecisionRecords();
        var api = new DecisionRecordService(store, "S");
        api.create(CREATE);
        assertThrows(SecurityException.class, () -> new DecisionRecordService(store, "  "));
        assertThrows(SecurityException.class, () -> new DecisionRecordService(store, null));
        var other = new DecisionRecordService(store, "T");
        var direct = event("choice", "adoption", Map.of("decision", "keep"));
        assertThrows(NoSuchElementException.class, () -> other.read("D"));
        assertThrows(NoSuchElementException.class, () -> other.append("D", direct));
        other.create(Map.of("id", "D", "input", "other", "assumptions", " unchanged "));
        other.append("D", direct);
        other.append("D", event("note", "evidence", Map.of("content", "standalone")));
        assertTrue(other.read("D").effectiveSelectionId().equals("choice") && other.read("D").assumptions().equals(" unchanged "));
        assertTrue(api.read("D").events().isEmpty());
    }

    private static void checkUnknown(DecisionRecordService api, DecisionRecord.SelectionStatus status) throws Exception {
        var view = api.read("D");
        assertTrue(view.selectionStatus() == status && view.effectiveSelectionId() == null);
        assertTrue(api.find(Map.of("adopted", "true")).isEmpty() && api.find(Map.of("adopted", "false")).isEmpty());
        assertTrue(api.find(Map.of("candidateId", "B")).equals(List.of(view)));
    }

    @Test
    void rejectsLineAndParagraphSeparatorsInRecordId() throws Exception {
        var api = new DecisionRecordService(new InMemoryDecisionRecords(), "S");
        assertThrows(IllegalArgumentException.class, () -> api.create(Map.of("id", "A\u2028B", "input", "x")));
        assertThrows(IllegalArgumentException.class, () -> api.create(Map.of("id", "A\u2029B", "input", "x")));
        assertTrue(api.create(Map.of("id", "A-B._~", "input", "x")).id().equals("A-B._~"));
    }

    @Test
    void createReservesIndexSpaceForEventAndCandidateKeys() throws Exception {
        var api = new DecisionRecordService(new InMemoryDecisionRecords(), "S");
        String max = "A".repeat(2497);
        api.create(Map.of("id", max, "input", "x"));
        var report = event("k", "report", Map.of("calculationId", "c", "modelVersion", "v",
                "source", Map.of("content", "original"), "candidates", List.of(candidate("x", false))));
        assertTrue(api.append(max, report).appended());
        assertTrue(api.read(max).events().size() == 1);
        assertThrows(IllegalArgumentException.class, () -> api.create(Map.of("id", "A".repeat(2498), "input", "x")));
        assertThrows(IllegalArgumentException.class, () -> api.create(Map.of("id", "A".repeat(2499), "input", "x")));
    }

    @Test
    void invalidRequestsLeaveNoEvidence() throws Exception {
        var api = new DecisionRecordService(new InMemoryDecisionRecords(), "S");
        var created = api.create(CREATE);
        assertThrows(IllegalArgumentException.class, () -> api.create(Map.of("id", "E", "input", "x", "businessSystemId", "T")));
        assertThrows(IllegalArgumentException.class, () -> api.find(Map.of("businessSystemId", "T")));
        assertThrows(IllegalArgumentException.class, () -> api.find(Map.of("adopted", "unknown")));
        assertThrows(IllegalArgumentException.class, () -> api.find(Map.of("recommended", List.of("true", "false"))));
        var invalid = List.of(
                event("k", "unknown", Map.of("content", "x")),
                event("k", "actual", Map.of("correctsKey", "actual", "result", "x")),
                event("k", "evidence", Map.of("businessSystemId", "T", "content", "x")),
                event("k", "adoption", Map.of("decision", "x", "supersedesSelectionId", " ")),
                event("k", "adoption", Map.of("decision", "x", "candidate", Map.of("candidateId", "B"))),
                event("k", "report", Map.of("calculationId", "X", "modelVersion", "v", "candidates", List.of(candidate("C", false)),
                        "source", Map.of("content", "x", "digest", "f".repeat(64)))),
                event("k", "report", Map.of("calculationId", "X", "modelVersion", "v", "source", Map.of("content", "x"),
                        "candidates", List.of(Map.of("candidateId", "B", "prediction", "x", "recommended", "false")))));
        for (var rejected : invalid) assertThrows(IllegalArgumentException.class, () -> api.append("D", rejected));
        assertThrows(IllegalArgumentException.class, () -> api.append("D", event("k", "evidence",
                Map.of("referenceKey", "missing", "content", "x"))));
        assertTrue(api.read("D").equals(created));
    }

    private static Map<String, Object> candidate(String id, boolean recommended) {
        return Map.of("candidateId", id, "prediction", " p\n", "recommended", recommended);
    }

    private static Map<String, Object> event(String key, String kind, Object payload) {
        return Map.of("key", key, "kind", kind, "payload", payload);
    }
}
