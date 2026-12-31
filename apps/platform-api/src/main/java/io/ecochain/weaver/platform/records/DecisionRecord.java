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
    /**
     * 创建可按原路径回读的快照，保留输入原文
     * @param businessSystemId 非空系统标识
     * @param id 非空单路径段
     * @param input 非空输入
     * @param assumptions 可空假设
     * @param runId 可空来源
     * @param events 非空列表，可无事件
     * @throws IllegalArgumentException 标识或文本非法、索引超限
     */
    public DecisionRecord {
        requireText(businessSystemId, "businessSystemId");
        requireText(id, "id");
        // 保留可编码的空格与 Unicode；排除路径分隔符、二次解码、相对路径和防火墙拒绝的行/段分隔符
        if (!id.matches("[ A-Za-z0-9._~\\x{A0}-\\x{2027}\\x{202A}-\\x{D7FF}\\x{E000}-\\x{10FFFF}-]+")
                || id.equals(".") || id.equals("..")) {
            throw new IllegalArgumentException("Invalid record id");
        }
        // 预留最短非空事件键和候选键，避免创建后任何追加都超过复合索引预算
        requireIndexSize(businessSystemId, id, MIN_INDEX_KEY, MIN_INDEX_KEY);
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

    /** 最短非空 ASCII 键。创建时为事件键和候选键各预留 1 个 UTF-8 字节。 */
    private static final String MIN_INDEX_KEY = "x";

    /**
     * 为默认 8 KiB PostgreSQL 页的 B-tree 元组预留头部、对齐和定长列空间
     * @param parts 同一索引中的非空文本列
     * @throws IllegalArgumentException 合计超过 2500 字节时拒绝写入
     */
    private static void requireIndexSize(String... parts) {
        int remaining = 2500;
        for (String part : parts) {
            remaining -= part.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if (remaining < 0) {
                throw new IllegalArgumentException("Index key exceeds 2500 UTF-8 bytes");
            }
        }
    }

    /**
     * 追加前按实际唯一索引分别校验，避免数据库写入失败
     * @param event 非空待追加事件
     * @return 新快照，重复投递时返回原快照
     * @throws IllegalArgumentException 索引超限或引用非法
     * @throws DecisionRecordConflictException 事件或报告冲突
     */
    DecisionRecord append(RecordEvent event) {
        requireIndexSize(businessSystemId, id, event.key());
        if (event.payload() instanceof CalculationReport report) {
            requireIndexSize(businessSystemId, id, report.calculationId(), report.modelVersion());
            for (Candidate candidate : report.candidates()) {
                requireIndexSize(businessSystemId, id, event.key(), candidate.candidateId());
            }
        }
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
