package io.ecochain.weaver.platform.records;

import org.springframework.stereotype.Repository;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import javax.sql.DataSource;

import io.ecochain.weaver.platform.records.DecisionRecord.CandidateFilter;
import static io.ecochain.weaver.platform.records.RecordEvent.*;

/** PostgreSQL 档案存储。每次操作独立提交，追加时按业务系统和档案锁定表头。 */
@Repository
public class JdbcDecisionRecords implements DecisionRecordStore {
    private final DataSource source;

    public JdbcDecisionRecords(DataSource source) {
        this.source = Objects.requireNonNull(source);
    }

    @Override
    public DecisionRecord create(String system, String id, String input, String assumptions, String runId)
            throws SQLException {
        var record = new DecisionRecord(system, id, input, assumptions, runId, List.of());
        return transaction(true, c -> {
            try (var p = c.prepareStatement("""
                    INSERT INTO dsp_record(system_id, record_id, input_text, assumptions, run_id)
                    VALUES (?, ?, ?, ?, ?) ON CONFLICT (system_id, record_id) DO NOTHING
                    """)) {
                bindScope(p, system, id);
                p.setString(3, input);
                p.setString(4, assumptions);
                p.setString(5, runId);
                if (p.executeUpdate() != 1) throw new DecisionRecordConflictException("Record already exists");
            }
            return record;
        });
    }

    @Override
    public DecisionRecord read(String system, String id) throws SQLException {
        return transaction(false, c -> load(c, system, id, false));
    }

    @Override
    public boolean append(String system, String id, RecordEvent event) throws SQLException {
        return transaction(true, c -> {
            // Writers lock one header. Under READ COMMITTED the following statements
            // see all events committed by the previous owner, including duplicate keys.
            var current = load(c, system, id, true);
            if (current.append(event) == current) return false;
            insertEvent(c, system, id, event);
            return true;
        });
    }

    @Override
    public List<DecisionRecord> find(String system, CandidateFilter filter) throws SQLException {
        RecordEvent.requireText(system, "system");
        Objects.requireNonNull(filter);
        return transaction(false, c -> {
            var headers = new ArrayList<DecisionRecord>();
            // Check all conditions on one physical candidate row. Fetch the full
            // matching records in two batched reads at the same database snapshot.
            try (var p = c.prepareStatement("""
                    SELECT r.record_id, r.input_text, r.assumptions, r.run_id
                      FROM dsp_record r
                     WHERE r.system_id = ? AND EXISTS (
                         SELECT 1 FROM dsp_record_event e
                         JOIN dsp_record_candidate k USING (system_id, record_id, event_key)
                         WHERE e.system_id = r.system_id AND e.record_id = r.record_id AND e.kind = 'report'
                           AND e.calculation_id = COALESCE(?, e.calculation_id)
                           AND e.model_version = COALESCE(?, e.model_version)
                           AND k.candidate_id = COALESCE(?, k.candidate_id)
                           AND k.recommended = COALESCE(?, k.recommended)
                     ) ORDER BY r.record_id
                    """)) {
                p.setString(1, system);
                p.setString(2, filter.calculationId());
                p.setString(3, filter.modelVersion());
                p.setString(4, filter.candidateId());
                p.setObject(5, filter.recommended(), java.sql.Types.BOOLEAN);
                try (var rows = p.executeQuery()) {
                    while (rows.next()) {
                        headers.add(new DecisionRecord(system, rows.getString(1), rows.getString(2),
                            rows.getString(3), rows.getString(4), List.of()));
                    }
                }
            }
            return hydrate(c, system, headers).stream().filter(r -> r.matches(filter)).toList();
        });
    }

    @Override
    public List<IndexEntry> index(String system, String after, String evidenceKey, int fetchSize) throws SQLException {
        RecordEvent.requireText(system, "system");
        return transaction(false, c -> {
            // 先选出本页和一条探测记录。证据键只影响入选资格，不影响整档计数。
            try (var p = c.prepareStatement("""
                    WITH page AS MATERIALIZED (
                        SELECT r.system_id, r.record_id
                          FROM dsp_record r
                         WHERE r.system_id = ?
                           AND (CAST(? AS text) IS NULL OR r.record_id COLLATE "C" > ?)
                           AND (CAST(? AS text) IS NULL OR EXISTS (
                               SELECT 1 FROM dsp_record_event k
                                WHERE k.system_id = r.system_id AND k.record_id = r.record_id
                                  AND k.kind = 'evidence' AND k.event_key COLLATE "C" = ?
                           ))
                         ORDER BY r.record_id COLLATE "C"
                         LIMIT ?
                    )
                    SELECT page.record_id, counts.*
                      FROM page
                      CROSS JOIN LATERAL (
                          SELECT count(*) AS event_count,
                                 count(*) FILTER (WHERE e.kind = 'report') AS report_count,
                                 count(*) FILTER (WHERE e.kind = 'adoption') AS adoption_count,
                                 count(*) FILTER (WHERE e.kind = 'actual') AS actual_count,
                                 count(*) FILTER (WHERE e.kind = 'correction') AS correction_count,
                                 count(*) FILTER (WHERE e.kind = 'evidence') AS evidence_count
                            FROM dsp_record_event e
                           WHERE e.system_id = page.system_id AND e.record_id = page.record_id
                      ) counts
                     ORDER BY page.record_id COLLATE "C"
                    """)) {
                p.setString(1, system);
                p.setString(2, after);
                p.setString(3, after);
                p.setString(4, evidenceKey);
                p.setString(5, evidenceKey);
                p.setInt(6, fetchSize);
                var entries = new ArrayList<IndexEntry>();
                try (var rows = p.executeQuery()) {
                    while (rows.next()) {
                        entries.add(new IndexEntry(rows.getString("record_id"), rows.getLong("event_count"),
                                rows.getLong("report_count"), rows.getLong("adoption_count"),
                                rows.getLong("actual_count"), rows.getLong("correction_count"),
                                rows.getLong("evidence_count")));
                    }
                }
                return entries;
            }
        });
    }

    private static DecisionRecord load(Connection c, String system, String id, boolean lock) throws SQLException {
        DecisionRecord header;
        try (var p = c.prepareStatement("""
                SELECT input_text, assumptions, run_id FROM dsp_record
                WHERE system_id = ? AND record_id = ?
                """ + (lock ? " FOR UPDATE" : ""))) {
            bindScope(p, system, id);
            try (var rows = p.executeQuery()) {
                if (!rows.next()) throw new NoSuchElementException("Record not found");
                header = new DecisionRecord(system, id, rows.getString(1), rows.getString(2),
                    rows.getString(3), List.of());
            }
        }
        return hydrate(c, system, List.of(header)).getFirst();
    }

    private record ReportKey(String recordId, String eventKey) {}

    private static List<DecisionRecord> hydrate(Connection c, String system, List<DecisionRecord> headers)
            throws SQLException {
        if (headers.isEmpty()) return List.of();
        var ids = c.createArrayOf("text", headers.stream().map(DecisionRecord::id).toArray(String[]::new));
        Map<ReportKey, List<Candidate>> candidates = new HashMap<>();
        Map<String, List<RecordEvent>> events = new HashMap<>();
        try {
            try (var p = c.prepareStatement("""
                    SELECT record_id, event_key, candidate_id, prediction, recommended FROM dsp_record_candidate
                    WHERE system_id = ? AND record_id = ANY (?)
                    ORDER BY record_id, event_key, position_no
                    """)) {
                p.setString(1, system);
                p.setArray(2, ids);
                try (var rows = p.executeQuery()) {
                    while (rows.next()) {
                        var report = new ReportKey(rows.getString(1), rows.getString(2));
                        candidates.computeIfAbsent(report, unused -> new ArrayList<>())
                            .add(new Candidate(rows.getString(3), rows.getString(4), rows.getBoolean(5)));
                    }
                }
            }
            try (var p = c.prepareStatement("""
                    SELECT record_id, event_key, run_id, kind, content, content_is_digest,
                           calculation_id, model_version, candidate_id, reference_key
                    FROM dsp_record_event WHERE system_id = ? AND record_id = ANY (?) ORDER BY record_id, seq
                    """)) {
                p.setString(1, system);
                p.setArray(2, ids);
                try (var row = p.executeQuery()) {
                    while (row.next()) {
                        String id = row.getString("record_id"), key = row.getString("event_key");
                        String content = row.getString("content"), target = row.getString("reference_key");
                        String calc = row.getString("calculation_id"), version = row.getString("model_version");
                        String candidate = row.getString("candidate_id");
                        Payload payload = switch (row.getString("kind")) {
                            case "report" -> new CalculationReport(calc, version,
                                row.getBoolean("content_is_digest") ? new Sha256Ref(content) : new Original(content),
                                candidates.getOrDefault(new ReportKey(id, key), List.of()));
                            case "adoption" -> new Adoption(content, candidate == null ? null :
                                new CandidateRef(calc, candidate, version), target);
                            case "evidence" -> new Evidence(target, content);
                            case "actual" -> new Actual(target, content);
                            case "correction" -> new Correction(target, content);
                            default -> throw new SQLException("Unrecognized record event");
                        };
                        events.computeIfAbsent(id, unused -> new ArrayList<>())
                            .add(new RecordEvent(key, row.getString("run_id"), payload));
                    }
                }
            }
        } finally {
            ids.free();
        }
        return headers.stream().map(h -> new DecisionRecord(system, h.id(), h.input(), h.assumptions(), h.runId(),
            events.getOrDefault(h.id(), List.of()))).toList();
    }

    private record Columns(String kind, String text, boolean digest, String calculation,
                           String version, String candidate, String target) {
        static Columns of(Payload payload) {
            return switch (payload) {
                case CalculationReport r -> {
                    String text = switch (r.source()) {
                        case Original o -> o.content();
                        case Sha256Ref ref -> ref.digest();
                    };
                    yield new Columns("report", text, r.source() instanceof Sha256Ref,
                        r.calculationId(), r.modelVersion(), null, null);
                }
                case Adoption a -> {
                    var ref = a.candidate();
                    yield new Columns("adoption", a.decision(), false, ref == null ? null : ref.calculationId(),
                        ref == null ? null : ref.modelVersion(), ref == null ? null : ref.candidateId(),
                        a.supersedesSelectionId());
                }
                case Evidence e -> new Columns("evidence", e.content(), false, null, null, null, e.referenceKey());
                case Actual a -> new Columns("actual", a.result(), false, null, null, null, a.adoptionKey());
                case Correction x -> new Columns("correction", x.result(), false, null, null, null, x.correctsKey());
            };
        }
    }

    private static void insertEvent(Connection c, String system, String id, RecordEvent e) throws SQLException {
        var cols = Columns.of(e.payload());
        try (var p = c.prepareStatement("""
                INSERT INTO dsp_record_event (system_id, record_id, event_key, run_id, kind, content,
                    content_is_digest, calculation_id, model_version, candidate_id, reference_key)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            bindScope(p, system, id);
            p.setString(3, e.key());
            p.setString(4, e.runId());
            p.setString(5, cols.kind());
            p.setString(6, cols.text());
            p.setBoolean(7, cols.digest());
            p.setString(8, cols.calculation());
            p.setString(9, cols.version());
            p.setString(10, cols.candidate());
            p.setString(11, cols.target());
            p.executeUpdate();
        }
        if (e.payload() instanceof CalculationReport report) {
            try (var p = c.prepareStatement("""
                    INSERT INTO dsp_record_candidate
                        (system_id, record_id, event_key, position_no, candidate_id, prediction, recommended)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """)) {
                bindScope(p, system, id);
                p.setString(3, e.key());
                int position = 0;
                for (Candidate k : report.candidates()) {
                    p.setInt(4, position++);
                    p.setString(5, k.candidateId());
                    p.setString(6, k.prediction());
                    p.setBoolean(7, k.recommended());
                    p.addBatch();
                }
                p.executeBatch();
            }
        }
    }

    private static void bindScope(PreparedStatement p, String system, String id) throws SQLException {
        p.setString(1, system);
        p.setString(2, id);
    }

    @FunctionalInterface
    private interface Operation<T> { T apply(Connection c) throws SQLException; }

    private <T> T transaction(boolean write, Operation<T> op) throws SQLException {
        try (var c = source.getConnection()) {
            c.setTransactionIsolation(write ? Connection.TRANSACTION_READ_COMMITTED :
                Connection.TRANSACTION_REPEATABLE_READ);
            c.setReadOnly(!write);
            c.setAutoCommit(false);
            try {
                T result = op.apply(c);
                c.commit();
                return result;
            } catch (SQLException | RuntimeException | Error failure) {
                try { c.rollback(); } catch (SQLException rollback) { failure.addSuppressed(rollback); }
                throw failure;
            }
        }
    }
}
