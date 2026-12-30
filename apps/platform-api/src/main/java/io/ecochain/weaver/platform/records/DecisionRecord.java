package io.ecochain.weaver.platform.records;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import static io.ecochain.weaver.platform.records.RecordEvent.*;

/** 按追加顺序保存证据的只读快照。 */
public record DecisionRecord(String businessSystemId, String id, String input, String assumptions,
                             String runId, List<RecordEvent> events) {
    public DecisionRecord {
        requireText(businessSystemId, "businessSystemId");
        requireText(id, "id");
        requireText(input, "input");
        if (runId != null) requireText(runId, "runId");
        events = List.copyOf(events);
    }

    /** null 表示不限制该字段。指定 adopted 时必须能确定有效选择。 */
    public record CandidateFilter(String calculationId, String candidateId, String modelVersion,
                                  Boolean recommended, Boolean adopted) {
        private boolean matches(CandidateRef ref, boolean isRecommended, boolean isAdopted) {
            return (calculationId == null || calculationId.equals(ref.calculationId()))
                    && (candidateId == null || candidateId.equals(ref.candidateId()))
                    && (modelVersion == null || modelVersion.equals(ref.modelVersion()))
                    && (recommended == null || recommended == isRecommended)
                    && (adopted == null || adopted == isAdopted);
        }
    }

    public enum SelectionStatus { NONE, EFFECTIVE, CONFLICT }

    private record SelectionResolution(SelectionStatus status, String id, Adoption adoption) {
        static final SelectionResolution NONE = new SelectionResolution(SelectionStatus.NONE, null, null);
        static final SelectionResolution CONFLICT = new SelectionResolution(SelectionStatus.CONFLICT, null, null);
    }

    public SelectionStatus selectionStatus() {
        return resolveSelection().status();
    }

    public Optional<String> effectiveSelectionId() {
        return Optional.ofNullable(resolveSelection().id());
    }

    /** 保留旧入口，返回完整替代链的末端选择。 */
    public Optional<Adoption> latestAdoption() {
        return Optional.ofNullable(resolveSelection().adoption());
    }

    private SelectionResolution resolveSelection() {
        var selections = new HashMap<String, Adoption>();
        var successor = new HashMap<String, String>();
        for (var event : events) {
            if (!(event.payload() instanceof Adoption choice)) continue;
            // null 是根的前驱。每个前驱只能有一个后继，包括根的位置。
            if (selections.putIfAbsent(event.key(), choice) != null
                    || successor.putIfAbsent(choice.supersedesSelectionId(), event.key()) != null) {
                return SelectionResolution.CONFLICT;
            }
        }
        if (selections.isEmpty()) return SelectionResolution.NONE;

        // 从唯一根出发，每步移除一条选择。提前走到末端说明有断链或未覆盖的环。
        String id = null;
        while (!successor.isEmpty()) {
            id = successor.remove(id);
            if (id == null) return SelectionResolution.CONFLICT;
        }
        return new SelectionResolution(SelectionStatus.EFFECTIVE, id, selections.get(id));
    }

    public List<CandidateRef> candidatesWithoutOriginal() {
        return reports().filter(report -> report.source() instanceof Sha256Ref)
                .flatMap(report -> report.candidates().stream().map(report::ref)).toList();
    }

    boolean matches(CandidateFilter filter) {
        var effective = latestAdoption();
        if (filter.adopted() != null && effective.isEmpty()) return false;
        var selected = effective.map(Adoption::candidate).orElse(null);
        return reports().anyMatch(report -> report.candidates().stream().anyMatch(candidate -> {
            var ref = report.ref(candidate);
            return filter.matches(ref, candidate.recommended(), ref.equals(selected));
        }));
    }

    DecisionRecord append(RecordEvent event) {
        var existing = byKey(event.key());
        if (existing.isPresent()) {
            if (existing.get().equals(event)) return this;
            throw new DecisionRecordConflictException("Event key already used with different content");
        }
        validate(event.payload());
        var updated = new ArrayList<>(events);
        updated.add(event);
        return new DecisionRecord(businessSystemId, id, input, assumptions, runId, updated);
    }

    private void validate(Payload payload) {
        switch (payload) {
            case Evidence e -> {
                if (e.referenceKey() != null) target(e.referenceKey());
            }
            case CalculationReport report -> {
                if (reports().anyMatch(other -> other.calculationId().equals(report.calculationId())
                        && other.modelVersion().equals(report.modelVersion()))) {
                    throw new DecisionRecordConflictException("Calculation report already recorded");
                }
            }
            case Adoption adoption -> {
                var ref = adoption.candidate();
                if (ref != null && reports().noneMatch(report ->
                        report.candidates().stream().map(report::ref).anyMatch(ref::equals))) {
                    throw new IllegalArgumentException("Unknown candidate");
                }
            }
            case Actual actual -> {
                if (!(target(actual.adoptionKey()) instanceof Adoption)) {
                    throw new IllegalArgumentException("Actual must reference an adoption");
                }
            }
            case Correction correction -> {
                var previous = target(correction.correctsKey());
                if (!(previous instanceof Actual || previous instanceof Correction)) {
                    throw new IllegalArgumentException("Correction must reference an actual or correction");
                }
            }
        }
    }

    private Stream<CalculationReport> reports() {
        return events.stream().map(RecordEvent::payload)
                .filter(CalculationReport.class::isInstance).map(CalculationReport.class::cast);
    }

    private Optional<RecordEvent> byKey(String key) {
        return events.stream().filter(event -> event.key().equals(key)).findFirst();
    }

    private Payload target(String key) {
        return byKey(key).orElseThrow(() -> new IllegalArgumentException("Unknown event key")).payload();
    }
}
