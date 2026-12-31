package io.ecochain.weaver.platform.records;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static io.ecochain.weaver.platform.records.RecordEvent.*;

/** 按请求绑定已授权范围。由平台解析 JSON 对象和路径，不从请求数据读取身份。 */
public final class DecisionRecordService {
    private final DecisionRecordStore store;
    private final String system;

    public DecisionRecordService(DecisionRecordStore store, String verifiedBusinessSystemId) {
        if (verifiedBusinessSystemId == null || verifiedBusinessSystemId.isBlank()) {
            throw new SecurityException("Missing authorized business system");
        }
        this.store = Objects.requireNonNull(store);
        this.system = verifiedBusinessSystemId;
    }

    public record AppendResult(boolean appended) {}

    public record IndexPage(List<DecisionRecordStore.IndexEntry> items, boolean hasMore) {}

    public record Event(String key, String runId, String kind, Payload payload) {
        static Event from(RecordEvent event) {
            String kind = switch (event.payload()) {
                case CalculationReport ignored -> "report";
                case Adoption ignored -> "adoption";
                case Actual ignored -> "actual";
                case Correction ignored -> "correction";
                case Evidence ignored -> "evidence";
            };
            return new Event(event.key(), event.runId(), kind, event.payload());
        }
    }

    public record View(String id, String input, String assumptions, String runId, List<Event> events,
                       DecisionRecord.SelectionStatus selectionStatus,
                       @JsonInclude(JsonInclude.Include.ALWAYS) String effectiveSelectionId,
                       List<CandidateRef> candidatesWithoutOriginal) {
        static View from(DecisionRecord record) {
            return new View(record.id(), record.input(), record.assumptions(), record.runId(),
                    record.events().stream().map(Event::from).toList(), record.selectionStatus(),
                    record.effectiveSelectionId().orElse(null), record.candidatesWithoutOriginal());
        }
    }

    public View create(Map<String, ?> body) throws SQLException {
        fields(body, "id", "input", "assumptions", "runId");
        return View.from(store.create(system, text(body, "id"), text(body, "input"),
                text(body, "assumptions"), text(body, "runId")));
    }

    public View read(String recordId) throws SQLException {
        requireText(recordId, "recordId");
        return View.from(store.read(system, recordId));
    }

    public AppendResult append(String recordId, Map<String, ?> body) throws SQLException {
        requireText(recordId, "recordId");
        fields(body, "key", "runId", "kind", "payload");
        String kind = text(body, "kind");
        requireText(kind, "kind");
        var event = new RecordEvent(text(body, "key"), text(body, "runId"), payload(kind, body.get("payload")));
        return new AppendResult(store.append(system, recordId, event));
    }

    /** 查询参数为平台解码后的单值字符串。缺省与显式 false 必须分开。 */
    public List<View> find(Map<String, ?> query) throws SQLException {
        validateQuery(query, "calculationId", "candidateId", "modelVersion", "recommended", "adopted");
        var filter = new DecisionRecord.CandidateFilter(text(query, "calculationId"), text(query, "candidateId"),
                text(query, "modelVersion"), flag(query, "recommended"), flag(query, "adopted"));
        return store.find(system, filter).stream().map(View::from).toList();
    }

    public IndexPage index(Map<String, ?> query) throws SQLException {
        validateQuery(query, "limit", "after", "evidenceKey");
        String rawLimit = text(query, "limit");
        if (rawLimit != null && !rawLimit.matches("[1-9][0-9]?|100")) {
            throw new IllegalArgumentException("Invalid decision record page size");
        }
        int limit = rawLimit == null ? 20 : Integer.parseInt(rawLimit);
        var rows = store.index(system, text(query, "after"), text(query, "evidenceKey"), limit + 1);
        return new IndexPage(List.copyOf(rows.subList(0, Math.min(limit, rows.size()))), rows.size() > limit);
    }

    private static void validateQuery(Map<String, ?> query, String... allowed) {
        fields(query, allowed);
        for (String key : query.keySet()) requireText(text(query, key), key);
    }

    private static Boolean flag(Map<String, ?> query, String name) {
        return switch (text(query, name)) {
            case null -> null;
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("Invalid boolean query parameter");
        };
    }

    private static Payload payload(String kind, Object value) {
        return switch (kind) {
            case "report" -> {
                var p = fields(value, "calculationId", "modelVersion", "source", "candidates");
                var source = fields(p.get("source"), "content", "digest");
                if (source.size() != 1) throw new IllegalArgumentException("Expected one report source");
                Source original = source.containsKey("content") ? new Original(text(source, "content"))
                        : new Sha256Ref(text(source, "digest"));
                if (!(p.get("candidates") instanceof List<?> candidates)) {
                    throw new IllegalArgumentException("Expected candidate array");
                }
                yield new CalculationReport(text(p, "calculationId"), text(p, "modelVersion"), original,
                        candidates.stream().map(DecisionRecordService::candidate).toList());
            }
            case "adoption" -> {
                var p = fields(value, "decision", "candidate", "supersedesSelectionId");
                yield new Adoption(text(p, "decision"), reference(p.get("candidate")), text(p, "supersedesSelectionId"));
            }
            case "actual" -> {
                var p = fields(value, "adoptionKey", "result");
                yield new Actual(text(p, "adoptionKey"), text(p, "result"));
            }
            case "correction" -> {
                var p = fields(value, "correctsKey", "result");
                yield new Correction(text(p, "correctsKey"), text(p, "result"));
            }
            case "evidence" -> {
                var p = fields(value, "referenceKey", "content");
                yield new Evidence(text(p, "referenceKey"), text(p, "content"));
            }
            default -> throw new IllegalArgumentException("Unknown event kind");
        };
    }

    private static Candidate candidate(Object value) {
        var c = fields(value, "candidateId", "prediction", "recommended");
        if (!(c.get("recommended") instanceof Boolean recommended)) {
            throw new IllegalArgumentException("Expected boolean recommended");
        }
        return new Candidate(text(c, "candidateId"), text(c, "prediction"), recommended);
    }

    private static CandidateRef reference(Object value) {
        if (value == null) return null;
        var ref = fields(value, "calculationId", "candidateId", "modelVersion");
        return new CandidateRef(text(ref, "calculationId"), text(ref, "candidateId"), text(ref, "modelVersion"));
    }

    private static Map<?, ?> fields(Object value, String... allowed) {
        if (!(value instanceof Map<?, ?> map) || !List.of(allowed).containsAll(map.keySet())) {
            throw new IllegalArgumentException("Expected object with known fields");
        }
        return map;
    }

    private static String text(Map<?, ?> map, String name) {
        Object value = map.get(name);
        if (value == null) return null;
        if (!(value instanceof String s)) throw new IllegalArgumentException("Expected string for " + name);
        // PostgreSQL text 无法保存 NUL，未配对代理项在 UTF-8 编码时会丢失原文。
        if (s.indexOf(0) >= 0 || s.codePoints().anyMatch(cp -> cp >= Character.MIN_SURROGATE
                && cp <= Character.MAX_SURROGATE)) {
            throw new IllegalArgumentException("Invalid text for " + name);
        }
        return s;
    }
}
