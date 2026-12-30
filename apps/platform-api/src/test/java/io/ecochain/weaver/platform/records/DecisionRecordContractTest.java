package io.ecochain.weaver.platform.records;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;

import io.ecochain.weaver.platform.records.DecisionRecord.CandidateFilter;
import io.ecochain.weaver.platform.records.DecisionRecord.SelectionStatus;

import static io.ecochain.weaver.platform.records.RecordEvent.*;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DecisionRecordContractTest {
    private static final CandidateRef FIRST = new CandidateRef("R1", "B", "v1");
    private static final CandidateRef SECOND = new CandidateRef("R2", "B", "v2");
    private static final CandidateFilter ANY = new CandidateFilter(null, null, null, null, null);

    @Test
    @DisplayName("无 Run、无计算的直接决定")
    void directDecision() {
        var store = new InMemoryDecisionRecords();
        var initial = store.create("S", "D", "input", "assumptions", null);
        var stay = new Adoption("keep", null);
        store.append("S", "D", new RecordEvent("choice", null, stay));
        var current = store.read("S", "D");
        assertTrue(initial.events().isEmpty() && current.runId() == null);
        assertTrue(current.input().equals("input") && current.assumptions().equals("assumptions"));
        checkEffective(current, "choice");
        assertTrue(current.latestAdoption().orElseThrow().equals(stay));
        assertTrue(store.find("S", ANY).isEmpty());
    }

    private static InMemoryDecisionRecords reportsOnly() {
        var store = new InMemoryDecisionRecords();
        store.create("S", "D", "input", null, null);
        store.append("S", "D", new RecordEvent("first", "run-1", new CalculationReport(
                "R1", "v1", new Original("report-1"), List.of(new Candidate("B", "p1", true)))));
        store.append("S", "D", new RecordEvent("second", "run-2", new CalculationReport(
                "R2", "v2", new Sha256Ref("a".repeat(64)),
                List.of(new Candidate("A", "p2a", true), new Candidate("B", "p2b", false)))));
        return store;
    }

    private static InMemoryDecisionRecords withSelections() {
        var store = reportsOnly();
        store.append("S", "D", new RecordEvent("pick-1", "run-1", new Adoption("first", FIRST)));
        store.append("S", "D", new RecordEvent("pick-2", null, new Adoption("second", SECOND, "pick-1")));
        return store;
    }

    @Test
    @DisplayName("业务系统和档案隔离")
    void scope() {
        var store = withSelections();
        var original = store.read("S", "D");
        var event = new RecordEvent("pick-1", null, new Adoption("keep", null, "pick-2"));
        assertThrows(NoSuchElementException.class, () -> store.read("T", "D"));
        assertThrows(NoSuchElementException.class, () -> store.append("T", "D", event));
        assertThrows(IllegalStateException.class, () -> store.create("S", "D", "changed", null, null));
        for (var other : List.of(store.create("T", "D", "other", null, null),
                                 store.create("S", "E", "other", null, null))) {
            var foreign = new RecordEvent("other", null, new Actual("pick-2", "result"));
            assertThrows(IllegalArgumentException.class, () -> store.append(other.businessSystemId(), other.id(), foreign));
            assertTrue(store.append(other.businessSystemId(), other.id(), event));
            var incomplete = store.read(other.businessSystemId(), other.id());
            assertTrue(incomplete.events().equals(List.of(event)) && incomplete.selectionStatus() == SelectionStatus.CONFLICT);
            store.append(other.businessSystemId(), other.id(), new RecordEvent("pick-2", null, new Adoption("own", null)));
            checkEffective(store.read(other.businessSystemId(), other.id()), "pick-1");
        }
        checkEffective(store.read("S", "D"), "pick-2");
        assertTrue(store.find("T", ANY).isEmpty());
        assertTrue(store.find("S", ANY).equals(List.of(original)));
    }

    @Test
    @DisplayName("跨 Run 采用与同候选组合筛选")
    void sameCandidate() {
        var store = withSelections();
        var record = store.read("S", "D");
        assertTrue(record.events().get(0).runId().equals("run-1") && record.events().get(1).runId().equals("run-2"));
        checkEffective(record, "pick-2");
        assertTrue(record.latestAdoption().orElseThrow().candidate().equals(SECOND));
        assertTrue(store.find("S", new CandidateFilter("R2", "B", "v2", false, true)).equals(List.of(record)));
        assertTrue(store.find("S", new CandidateFilter("R1", "B", "v1", true, false)).equals(List.of(record)));
        assertTrue(store.find("S", new CandidateFilter("R1", "B", "v2", null, null)).isEmpty());
        assertTrue(store.find("S", new CandidateFilter("R2", "B", null, true, null)).isEmpty());
        assertTrue(store.find("S", new CandidateFilter(null, "B", null, true, true)).isEmpty());
        store.append("S", "D", new RecordEvent("last", null, new Adoption("keep", null, "pick-2")));
        checkEffective(store.read("S", "D"), "last");
        assertTrue(store.find("S", new CandidateFilter(null, null, null, null, true)).isEmpty());
        assertTrue(store.find("S", new CandidateFilter("R2", "B", "v2", false, false)).size() == 1);
    }

    private static void checkEffective(DecisionRecord record, String id) {
        assertTrue(record.selectionStatus() == SelectionStatus.EFFECTIVE);
        assertTrue(record.effectiveSelectionId().orElseThrow().equals(id));
        var choice = record.latestAdoption().orElseThrow();
        assertTrue(record.events().stream().anyMatch(event -> event.key().equals(id) && event.payload().equals(choice)));
    }

    private static void checkUnresolved(DecisionRecord record, SelectionStatus status) {
        assertTrue(record.selectionStatus() == status);
        assertTrue(record.effectiveSelectionId().isEmpty() && record.latestAdoption().isEmpty());
        assertTrue(record.matches(new CandidateFilter("R1", "B", "v1", true, null)));
        assertTrue(!record.matches(new CandidateFilter(null, null, null, null, true)));
        assertTrue(!record.matches(new CandidateFilter(null, null, null, null, false)));
    }

    @Test
    @DisplayName("无选择和未关联选择的筛选边界")
    void unlinkedChoices() {
        var store = reportsOnly();
        checkUnresolved(store.read("S", "D"), SelectionStatus.NONE);
        store.append("S", "D", new RecordEvent("pick-1", "run-1", new Adoption("first", FIRST)));
        store.append("S", "D", new RecordEvent("pick-2", null, new Adoption("second", SECOND)));
        var conflict = store.read("S", "D");
        checkUnresolved(conflict, SelectionStatus.CONFLICT);
        assertTrue(conflict.events().size() == 4 && store.find("S", ANY).equals(List.of(conflict)));
        assertTrue(store.find("S", new CandidateFilter("R2", "B", "v2", false, true)).isEmpty());
        assertTrue(store.find("S", new CandidateFilter("R1", "B", "v1", true, false)).isEmpty());
    }

    private static RecordEvent choice(String id, String previous) {
        return new RecordEvent(id, null, new Adoption("select", FIRST, previous));
    }

    @Test
    @DisplayName("三条选择的全部投递顺序")
    void selectionOrder() {
        var a = new RecordEvent("a", null, new Adoption("initial", SECOND));
        var b = new RecordEvent("b", null, new Adoption("change", null, "a"));
        var c = choice("c", "b");
        for (var order : List.of(List.of(a, b, c), List.of(a, c, b), List.of(b, a, c),
                                 List.of(b, c, a), List.of(c, a, b), List.of(c, b, a))) {
            var store = reportsOnly();
            for (var event : order) assertTrue(store.append("S", "D", event));
            var record = store.read("S", "D");
            checkEffective(record, "c");
            assertTrue(record.events().subList(2, 5).equals(order));
            assertTrue(store.find("S", new CandidateFilter("R1", "B", "v1", true, true)).equals(List.of(record)));
            assertTrue(store.find("S", new CandidateFilter("R2", "B", "v2", false, true)).isEmpty());
        }
    }

    @Test
    @DisplayName("分叉、断链、环和存档重复 ID")
    void invalidChains() {
        var root = choice("a", null);
        for (var choices : List.of(
                List.of(root, choice("b", null)),
                List.of(root, choice("b", "a"), choice("c", "a")),
                List.of(choice("b", "missing")),
                List.of(root, choice("b", "first")), // first 是报告，不能充当选择
                List.of(choice("a", "a")),
                List.of(choice("a", "b"), choice("b", "a")),
                List.of(root, choice("b", "a"), choice("c", "d"), choice("d", "c")))) {
            var store = reportsOnly();
            for (var event : choices) assertTrue(store.append("S", "D", event));
            var record = store.read("S", "D");
            checkUnresolved(record, SelectionStatus.CONFLICT);
            assertTrue(record.events().subList(2, record.events().size()).equals(choices));
        }

        // 直接构造存档快照，覆盖正常追加会拦截的重复 ID。
        var events = new ArrayList<>(reportsOnly().read("S", "D").events());
        events.add(root);
        events.add(choice("a", "a"));
        var archived = new DecisionRecord("S", "D", "input", null, null, events);
        checkUnresolved(archived, SelectionStatus.CONFLICT);
        assertTrue(archived.events().equals(events));
    }

    @Test
    @DisplayName("选择重投、替代冲突和旧实绩归属")
    void selectionDelivery() {
        var store = reportsOnly();
        var old = choice("old", null);
        var actual = new RecordEvent("observed", null, new Actual("old", "a1"));
        var revised = choice("new", "old");
        var correction = new RecordEvent("fix", null, new Correction("observed", "a2"));
        for (var event : List.of(old, actual, revised, correction)) assertTrue(store.append("S", "D", event));
        assertTrue(!store.append("S", "D", new RecordEvent("old", null, new Adoption("select", FIRST))));
        assertTrue(!store.append("S", "D", choice("new", "old")));
        assertThrows(IllegalStateException.class, () -> store.append("S", "D", choice("new", null)));
        var record = store.read("S", "D");
        checkEffective(record, "new");
        assertTrue(record.events().subList(2, record.events().size()).equals(List.of(old, actual, revised, correction)));
    }

    @Test
    @DisplayName("候选标识和事件引用约束")
    void references() {
        var store = withSelections();
        var before = store.read("S", "D");
        assertThrows(IllegalArgumentException.class, () -> new Adoption("bad", FIRST, " "));
        assertThrows(IllegalArgumentException.class, () -> new Adoption("bad", FIRST, ""));
        for (var invalid : List.of(new Adoption("bad", new CandidateRef("R2", "B", "v1")),
                                   new Adoption("bad", new CandidateRef("R1", "A", "v1")),
                                   new Actual("first", "result"), new Correction("pick-2", "result"),
                                   new Correction("missing", "result"))) {
            assertThrows(IllegalArgumentException.class, () -> store.append("S", "D", new RecordEvent("bad", null, invalid)));
        }
        var b = new Candidate("B", "other", false);
        assertThrows(IllegalArgumentException.class, () -> new CalculationReport("R1", "v1", new Original("x"), List.of(b, b)));
        assertThrows(IllegalArgumentException.class, () -> new Sha256Ref("latest"));
        var changed = new CalculationReport("R1", "v1", new Original("x"), List.of(b));
        assertThrows(IllegalStateException.class, () -> store.append("S", "D", new RecordEvent("new", null, changed)));
        assertTrue(store.read("S", "D").equals(before));
    }

    @Test
    @DisplayName("实际、更正、重投和冲突")
    void delivery() {
        var store = withSelections();
        var actual = new RecordEvent("observed", null, new Actual("pick-2", "a1"));
        var correction = new RecordEvent("fix", null, new Correction("observed", "a2"));
        assertTrue(store.append("S", "D", actual));
        assertTrue(!store.append("S", "D", new RecordEvent("observed", null, new Actual("pick-2", "a1"))));
        assertTrue(store.append("S", "D", correction));
        assertTrue(!store.append("S", "D", actual) && !store.append("S", "D", correction));
        for (var conflict : List.of(new RecordEvent("observed", null, new Actual("pick-2", "a2")),
                                    new RecordEvent("observed", "another-run", actual.payload()),
                                    new RecordEvent("observed", null, correction.payload()))) {
            assertThrows(IllegalStateException.class, () -> store.append("S", "D", conflict));
        }
        var events = store.read("S", "D").events();
        assertTrue(events.size() == 6 && events.subList(4, 6).equals(List.of(actual, correction)));
        var report = (CalculationReport) events.get(1).payload();
        assertTrue(report.candidates().get(1).prediction().equals("p2b"));
    }

    @Test
    @DisplayName("不可变快照和原件缺失范围")
    void snapshots() {
        var store = withSelections();
        var snapshot = store.read("S", "D");
        assertTrue(snapshot.candidatesWithoutOriginal().equals(List.of(new CandidateRef("R2", "A", "v2"), SECOND)));
        var candidates = new ArrayList<>(List.of(new Candidate("C", "p3", true)));
        var report = new CalculationReport("R3", "v3", new Original("report-3"), candidates);
        store.append("S", "D", new RecordEvent("third", null, report));
        candidates.clear();
        assertThrows(UnsupportedOperationException.class, () -> report.candidates().clear());
        assertThrows(UnsupportedOperationException.class, () -> snapshot.events().clear());
        var current = store.read("S", "D");
        assertTrue(snapshot.events().size() == 4 && current.events().size() == 5);
        assertTrue(report.candidates().size() == 1 && current.equals(store.read("S", "D")));
    }
}
