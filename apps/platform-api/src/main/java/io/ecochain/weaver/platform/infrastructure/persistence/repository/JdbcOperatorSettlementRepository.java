package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import io.ecochain.weaver.platform.application.runtime.OperatorSettlement;
import io.ecochain.weaver.platform.application.runtime.OperatorSettlementRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

@Repository
public class JdbcOperatorSettlementRepository implements OperatorSettlementRepository {
    private final JdbcTemplate jdbc;

    public JdbcOperatorSettlementRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Override
    @Transactional
    public OperatorSettlement.Receipt settle(OperatorSettlement.Request request) {
        if (request == null) throw new IllegalArgumentException("settlement-request-required");
        Long fence = jdbc.query("SELECT fencing_token FROM platform_run WHERE id=? AND runtime_id=? FOR UPDATE",
                rs -> rs.next() ? rs.getLong(1) : null, request.runId(), request.runtimeId());
        if (fence == null || fence != request.fencingToken()) throw new IllegalStateException("settlement-fence-conflict");
        jdbc.queryForList("SELECT id FROM runtime_registration WHERE id=? FOR UPDATE", UUID.class, request.runtimeId());
        var capability = jdbc.query("""
                SELECT state,dispatch_generation,admission_fencing_token,acquired_at FROM runtime_dispatch_capability
                WHERE run_id=? AND runtime_id=? AND run_fencing_token=? FOR UPDATE
                """, rs -> rs.next() ? new Object[]{rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getObject(4, OffsetDateTime.class)} : null,
                request.runId(), request.runtimeId(), request.fencingToken());
        if (capability == null) throw new IllegalStateException("settlement-capability-conflict");
        long generation = (Long) capability[1];
        Long admissionFence = jdbc.query("SELECT fencing_token FROM runtime_execution_admission WHERE runtime_id=? FOR UPDATE",
                rs -> rs.next() ? rs.getLong(1) : 0L, request.runtimeId());
        if (admissionFence != (Long) capability[2]) throw new IllegalStateException("settlement-admission-fence-conflict");
        Optional<OperatorSettlement.Receipt> existing = find(request.idempotencyKey());
        if (existing.isPresent()) {
            Long receiptGeneration = generation(request.idempotencyKey());
            return receiptGeneration != null && receiptGeneration == generation && same(existing.get(), request)
                    ? existing.get() : conflict();
        }
        if (!"UNKNOWN".equals(capability[0])) throw new IllegalStateException("settlement-capability-conflict");
        if (request.decision() == OperatorSettlement.Decision.SETTLED) {
            Integer evidence = jdbc.queryForObject("""
                    SELECT count(*) FROM runtime_execution_recovery
                    WHERE run_id=? AND runtime_id=? AND execution_accepted=true
                      AND terminal_signal IN ('COMPLETED','ABORTED','FAILED')
                      AND evidence_digest=? AND completed_at IS NOT NULL
                      AND run_fencing_token=? AND admission_fencing_token=? AND dispatch_generation=?
                    """, Integer.class, request.runId(), request.runtimeId(), request.evidenceDigest(),
                    request.fencingToken(), capability[2], generation);
            if (evidence == null || evidence != 1) throw new IllegalStateException("settlement-terminal-evidence-missing");
            Integer projected = jdbc.queryForObject("""
                    SELECT count(*)
                    FROM runtime_execution_recovery recovery
                    JOIN platform_run run ON run.id=recovery.run_id
                      AND run.runtime_id=recovery.runtime_id
                      AND run.execution_id=recovery.execution_id
                    JOIN run_result result ON result.run_id=run.id
                    WHERE recovery.run_id=? AND recovery.runtime_id=?
                      AND recovery.evidence_digest=?
                      AND recovery.run_fencing_token=?
                      AND recovery.admission_fencing_token=?
                      AND recovery.dispatch_generation=?
                      AND recovery.execution_accepted=true
                      AND ((recovery.terminal_signal='COMPLETED'
                            AND run.status='SUCCEEDED' AND result.outcome='succeeded')
                        OR (recovery.terminal_signal='FAILED'
                            AND run.status='FAILED' AND result.outcome='failed')
                        OR (recovery.terminal_signal='ABORTED'
                            AND ((run.status='CANCELLED' AND result.outcome='cancelled')
                              OR (run.status='FAILED' AND result.outcome='failed'))))
                    """, Integer.class, request.runId(), request.runtimeId(), request.evidenceDigest(),
                    request.fencingToken(), capability[2], generation);
            if (projected == null || projected != 1) {
                throw new IllegalStateException("settlement-terminal-projection-missing");
            }
        }
        int inserted = jdbc.update("""
                INSERT INTO runtime_operator_settlement
                  (idempotency_key,run_id,runtime_id,fencing_token,dispatch_generation,actor,reason,evidence_digest,decision,created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING
                """, request.idempotencyKey(), request.runId(), request.runtimeId(), request.fencingToken(),
                generation, request.actor(), request.reason(), request.evidenceDigest(), request.decision().name(), at(request.createdAt()));
        if (inserted == 0) {
            OperatorSettlement.Receipt replay = find(request.idempotencyKey()).orElseThrow(
                    () -> new IllegalStateException("settlement-idempotency-conflict"));
            Long replayGeneration = generation(request.idempotencyKey());
            return replayGeneration != null && replayGeneration == generation && same(replay, request) ? replay : conflict();
        }
        int capabilityChanged = jdbc.update("""
                UPDATE runtime_dispatch_capability SET state=?,settled_at=clock_timestamp()
                WHERE run_id=? AND runtime_id=? AND run_fencing_token=?
                  AND admission_fencing_token=? AND dispatch_generation=? AND state='UNKNOWN'
                """, request.decision().name(), request.runId(), request.runtimeId(), request.fencingToken(),
                admissionFence, generation);
        if (capabilityChanged != 1) throw new IllegalStateException("settlement-capability-conflict");
        return find(request.idempotencyKey()).orElseThrow(() -> new IllegalStateException("settlement-receipt-missing"));
    }

    @Override
    public Optional<OperatorSettlement.Receipt> find(String idempotencyKey) {
        if (idempotencyKey == null) return Optional.empty();
        return jdbc.query("SELECT * FROM runtime_operator_settlement WHERE idempotency_key=?", this::map, idempotencyKey)
                .stream().findFirst();
    }

    private Long generation(String idempotencyKey) {
        return jdbc.query("SELECT dispatch_generation FROM runtime_operator_settlement WHERE idempotency_key=?",
                rs -> rs.next() ? rs.getLong(1) : null, idempotencyKey);
    }

    private static boolean same(OperatorSettlement.Receipt r, OperatorSettlement.Request q) {
        return r.runId().equals(q.runId()) && r.runtimeId().equals(q.runtimeId()) && r.fencingToken() == q.fencingToken()
                && r.actor().equals(q.actor()) && r.reason().equals(q.reason()) && r.evidenceDigest().equals(q.evidenceDigest())
                && r.decision() == q.decision() && r.createdAt().equals(q.createdAt());
    }

    private static <T> T conflict() { throw new IllegalStateException("settlement-idempotency-conflict"); }
    private static OffsetDateTime at(java.time.Instant i) { return i.atOffset(ZoneOffset.UTC); }
    private OperatorSettlement.Receipt map(ResultSet rs, int ignored) throws SQLException {
        return new OperatorSettlement.Receipt(rs.getString("idempotency_key"), rs.getObject("run_id", UUID.class),
                rs.getObject("runtime_id", UUID.class), rs.getLong("fencing_token"), rs.getString("actor"),
                rs.getString("reason"), rs.getString("evidence_digest"),
                OperatorSettlement.Decision.valueOf(rs.getString("decision")), rs.getTimestamp("created_at").toInstant());
    }
}
