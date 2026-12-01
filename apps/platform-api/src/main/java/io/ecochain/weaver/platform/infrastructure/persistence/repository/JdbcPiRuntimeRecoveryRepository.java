package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryPort;
import io.ecochain.weaver.platform.infrastructure.runtime.pi.PiRuntimeRecoveryMutation;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/**
 * Durable, provider-neutral Pi recovery projection.
 *
 * <p>The execution identity is deliberately opaque. This repository never
 * parses it or consults a provider journal; the only provider fact persisted
 * here is the bounded recovery signal used by the control plane.</p>
 */
@Repository
public class JdbcPiRuntimeRecoveryRepository implements PiRuntimeRecoveryMutation {
    private final JdbcTemplate jdbc;

    public JdbcPiRuntimeRecoveryRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional
    public boolean recordRecoveryEvidence(RuntimeRecoveryPort.RecoveryResult recovery, Instant projectedAt) {
        if (recovery == null || projectedAt == null || recovery.observedAt() == null
                || recovery.evidenceDigest() == null) return false;
        OffsetDateTime completedAt = recovery.terminalSignal() == RuntimeRecoveryPort.TerminalSignal.NONE
                || recovery.terminalSignal() == RuntimeRecoveryPort.TerminalSignal.AMBIGUOUS
                ? null : at(recovery.observedAt());
        CapabilityLock capability = jdbc.query("""
                SELECT run_fencing_token,admission_fencing_token,dispatch_generation
                FROM runtime_dispatch_capability
                WHERE run_id=? AND runtime_id=? AND state='UNKNOWN' FOR UPDATE
                """, rs -> rs.next() ? new CapabilityLock(rs.getLong(1), rs.getLong(2), rs.getLong(3)) : null,
                recovery.runId(), recovery.runtimeId());
        // A settled/released capability may receive an exact retry after the
        // original projection committed.  It is safe to acknowledge only the
        // exact durable row; a new observation must have a current UNKNOWN
        // capability and is rejected rather than being persisted un-fenced.
        if (capability == null) return exactRecoveryRetry(recovery, completedAt);
        int changed = jdbc.update("""
                INSERT INTO runtime_execution_recovery
                  (run_id,runtime_id,execution_id,execution_accepted,terminal_signal,observed_at,
                   completed_at,evidence_digest,uncertainty_reason,observed_cursor,provider_state_version,
                   state_version,updated_at,run_fencing_token,admission_fencing_token,dispatch_generation)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                ON CONFLICT (runtime_id, execution_id) DO UPDATE SET
                  execution_accepted=(runtime_execution_recovery.execution_accepted OR EXCLUDED.execution_accepted),
                  terminal_signal=EXCLUDED.terminal_signal, completed_at=EXCLUDED.completed_at,
                  observed_at=EXCLUDED.observed_at,
                  evidence_digest=EXCLUDED.evidence_digest, uncertainty_reason=EXCLUDED.uncertainty_reason,
                  observed_cursor=EXCLUDED.observed_cursor,
                  provider_state_version=EXCLUDED.provider_state_version,
                  run_fencing_token=EXCLUDED.run_fencing_token,
                  admission_fencing_token=EXCLUDED.admission_fencing_token,
                  dispatch_generation=EXCLUDED.dispatch_generation,
                  state_version=runtime_execution_recovery.state_version+1,
                  updated_at=EXCLUDED.updated_at
                WHERE runtime_execution_recovery.run_id=EXCLUDED.run_id
                  AND runtime_execution_recovery.runtime_id=EXCLUDED.runtime_id
                  AND runtime_execution_recovery.execution_id=EXCLUDED.execution_id
                  AND EXCLUDED.observed_at >= runtime_execution_recovery.observed_at
                  AND EXCLUDED.observed_cursor >= runtime_execution_recovery.observed_cursor
                  AND ((EXCLUDED.provider_state_version > 0
                        AND EXCLUDED.provider_state_version > runtime_execution_recovery.provider_state_version)
                    OR (EXCLUDED.provider_state_version = 0
                        AND runtime_execution_recovery.provider_state_version = 0
                        AND (EXCLUDED.observed_at > runtime_execution_recovery.observed_at
                          OR EXCLUDED.observed_cursor > runtime_execution_recovery.observed_cursor)))
                  AND runtime_execution_recovery.run_fencing_token=EXCLUDED.run_fencing_token
                  AND runtime_execution_recovery.admission_fencing_token=EXCLUDED.admission_fencing_token
                  AND runtime_execution_recovery.dispatch_generation=EXCLUDED.dispatch_generation
                  AND (runtime_execution_recovery.terminal_signal IN ('NONE','AMBIGUOUS')
                    OR runtime_execution_recovery.terminal_signal=EXCLUDED.terminal_signal)
                """, recovery.runId(), recovery.runtimeId(), recovery.executionId(), recovery.executionAccepted(),
                recovery.terminalSignal().name(), at(recovery.observedAt()), completedAt,
                recovery.evidenceDigest(), recovery.uncertaintyReason(), recovery.observedCursor(),
                recovery.stateVersion(), 0L,
                at(projectedAt), capability.runFence(), capability.admissionFence(), capability.generation());
        if (changed == 1) return true;
        Integer exact = jdbc.queryForObject("""
                SELECT count(*) FROM runtime_execution_recovery
                WHERE run_id=? AND runtime_id=? AND execution_id=? AND execution_accepted=?
                  AND terminal_signal=? AND observed_at=? AND completed_at IS NOT DISTINCT FROM ?
                  AND evidence_digest=? AND uncertainty_reason IS NOT DISTINCT FROM ?
                  AND observed_cursor=? AND provider_state_version=?
                  AND run_fencing_token IS NOT DISTINCT FROM ?
                  AND admission_fencing_token IS NOT DISTINCT FROM ?
                  AND dispatch_generation IS NOT DISTINCT FROM ?
                """, Integer.class, recovery.runId(), recovery.runtimeId(), recovery.executionId(),
                recovery.executionAccepted(), recovery.terminalSignal().name(), at(recovery.observedAt()),
                completedAt, recovery.evidenceDigest(), recovery.uncertaintyReason(), recovery.observedCursor(),
                recovery.stateVersion(), capability.runFence(), capability.admissionFence(), capability.generation());
        return exact != null && exact == 1;
    }

    private boolean exactRecoveryRetry(RuntimeRecoveryPort.RecoveryResult recovery, OffsetDateTime completedAt) {
        Integer exact = jdbc.queryForObject("""
                SELECT count(*) FROM runtime_execution_recovery
                WHERE run_id=? AND runtime_id=? AND execution_id=? AND execution_accepted=?
                  AND terminal_signal=? AND observed_at=? AND completed_at IS NOT DISTINCT FROM ?
                  AND evidence_digest=? AND uncertainty_reason IS NOT DISTINCT FROM ?
                  AND observed_cursor=? AND provider_state_version=?
                  AND run_fencing_token IS NOT NULL AND admission_fencing_token IS NOT NULL
                  AND dispatch_generation IS NOT NULL
                """, Integer.class, recovery.runId(), recovery.runtimeId(), recovery.executionId(),
                recovery.executionAccepted(), recovery.terminalSignal().name(), at(recovery.observedAt()),
                completedAt, recovery.evidenceDigest(), recovery.uncertaintyReason(), recovery.observedCursor(),
                recovery.stateVersion());
        return exact != null && exact == 1;
    }

    @Override
    @Transactional
    public boolean bindRecoveredExecution(UUID runId, UUID runtimeId, String executionId, Instant observedAt) {
        require(runId, runtimeId, executionId, observedAt);
        List<RunLock> runs = lock(runId, runtimeId);
        if (runs.isEmpty()) return false;
        RunLock run = runs.getFirst();
        if (run.resultPresent() || run.executionId() != null || !run.status().equals("DISPATCHING")) return false;
        CapabilityLock capability = currentCapability(runId, runtimeId);
        if (capability == null) return false;
        Integer evidence = jdbc.queryForObject("""
                SELECT count(*) FROM runtime_execution_recovery
                WHERE run_id=? AND runtime_id=? AND execution_id=? AND execution_accepted=true
                  AND run_fencing_token=? AND admission_fencing_token=? AND dispatch_generation=?
                """, Integer.class, runId, runtimeId, executionId,
                capability.runFence(), capability.admissionFence(), capability.generation());
        if (evidence == null || evidence != 1) return false;
        int bound = jdbc.update("""
                UPDATE platform_run SET execution_id=?, status='RUNNING', state_version=state_version+1,
                  updated_at=?
                WHERE id=? AND runtime_id=? AND status='DISPATCHING' AND execution_id IS NULL AND result IS NULL
                """, executionId, at(observedAt), runId, runtimeId);
        if (bound != 1) throw new IllegalStateException("runtime-recovery-bind-race");
        return true;
    }

    @Override
    @Transactional
    public boolean settleRecoveredExecution(UUID runId, UUID runtimeId, String executionId,
                                            RuntimeRecoveryPort.TerminalSignal terminalSignal,
                                            Instant completedAt, Instant observedAt) {
        require(runId, runtimeId, executionId, observedAt);
        if (terminalSignal == null || terminalSignal == RuntimeRecoveryPort.TerminalSignal.NONE
                || terminalSignal == RuntimeRecoveryPort.TerminalSignal.AMBIGUOUS || completedAt == null) return false;
        List<RunLock> runs = lock(runId, runtimeId);
        if (runs.isEmpty()) return false;
        RunLock run = runs.getFirst();
        if (!executionId.equals(run.executionId())) return false;
        CapabilityLock capability = currentCapability(runId, runtimeId);
        if (capability == null) {
            // Exact terminal retries after the run was settled are handled by
            // the durable run/result state below; no new settlement is allowed.
            return run.resultPresent() && exactTerminalRetry(
                    runId, runtimeId, executionId, terminalSignal, run.status());
        }
        String target = terminalSignal == RuntimeRecoveryPort.TerminalSignal.COMPLETED ? "SUCCEEDED"
                : terminalSignal == RuntimeRecoveryPort.TerminalSignal.ABORTED && cancellationRequested(runId)
                ? "CANCELLED" : "FAILED";
        Integer evidence = jdbc.queryForObject("""
                SELECT count(*) FROM runtime_execution_recovery
                WHERE run_id=? AND runtime_id=? AND execution_id=? AND execution_accepted=true
                  AND terminal_signal=? AND completed_at IS NOT NULL
                  AND run_fencing_token=? AND admission_fencing_token=? AND dispatch_generation=?
                """, Integer.class, runId, runtimeId, executionId, terminalSignal.name(),
                capability.runFence(), capability.admissionFence(), capability.generation());
        if (evidence == null || evidence != 1) return false;
        if (run.resultPresent()) {
            Integer result = jdbc.queryForObject("""
                    SELECT count(*) FROM run_result
                    WHERE run_id=? AND outcome=?
                    """, Integer.class, runId, target.toLowerCase());
            return result != null && result == 1 && run.status().equals(target);
        }
        if (!run.status().equals("RUNNING")) return false;
        String resultJson = "{\"recovered\":true,\"execution_id\":\""
                + jsonEscape(executionId) + "\",\"terminal_signal\":\""
                + terminalSignal.name() + "\"}";
        jdbc.update("""
                INSERT INTO run_result(run_id,outcome,summary,output,artifacts,completed_at)
                VALUES (?, ?, ?, CAST(? AS jsonb), '[]'::jsonb, ?)
                """, runId, target.toLowerCase(),
                "Recovered terminal execution from provider-neutral recovery evidence",
                resultJson, at(completedAt));
        int settled = jdbc.update("""
                UPDATE platform_run SET status=?, result=CAST(? AS jsonb), state_version=state_version+1, updated_at=?,
                  lease_owner=NULL, lease_expires_at=NULL
                  WHERE id=? AND runtime_id=? AND execution_id=? AND status='RUNNING' AND result IS NULL
                """, target, resultJson, at(observedAt), runId, runtimeId, executionId);
        if (settled != 1) throw new IllegalStateException("runtime-recovery-settlement-race");
        jdbc.update("""
                UPDATE outbox_event SET status='PUBLISHED',published_at=?,lease_owner=NULL,lease_expires_at=NULL
                WHERE aggregate_id=? AND event_type='run.cancel' AND status<>'PUBLISHED'
                """, at(observedAt), runId);
        return true;
    }

    private List<RunLock> lock(UUID runId, UUID runtimeId) {
        return jdbc.query("""
                SELECT status,execution_id,(result IS NOT NULL) result_present
                FROM platform_run WHERE id=? AND runtime_id=? FOR UPDATE
        """, (rs, row) -> new RunLock(rs.getString("status"), rs.getString("execution_id"),
                rs.getBoolean("result_present")), runId, runtimeId);
    }

    private CapabilityLock currentCapability(UUID runId, UUID runtimeId) {
        return jdbc.query("""
                SELECT run_fencing_token,admission_fencing_token,dispatch_generation
                FROM runtime_dispatch_capability
                WHERE run_id=? AND runtime_id=? AND state='UNKNOWN' FOR UPDATE
                """, rs -> rs.next() ? new CapabilityLock(rs.getLong(1), rs.getLong(2), rs.getLong(3)) : null,
                runId, runtimeId);
    }

    private boolean exactTerminalRetry(UUID runId, UUID runtimeId, String executionId,
                                       RuntimeRecoveryPort.TerminalSignal signal, String runStatus) {
        String target = runStatus.toLowerCase();
        if (signal == RuntimeRecoveryPort.TerminalSignal.COMPLETED && !"SUCCEEDED".equals(runStatus)
                || signal == RuntimeRecoveryPort.TerminalSignal.FAILED && !"FAILED".equals(runStatus)
                || signal == RuntimeRecoveryPort.TerminalSignal.ABORTED
                && !"FAILED".equals(runStatus) && !"CANCELLED".equals(runStatus)) return false;
        Integer count = jdbc.queryForObject("""
                SELECT count(*) FROM run_result result
                JOIN runtime_execution_recovery recovery ON recovery.run_id=result.run_id
                WHERE result.run_id=? AND result.outcome=? AND recovery.runtime_id=?
                  AND recovery.execution_id=? AND recovery.execution_accepted=true
                  AND recovery.terminal_signal=? AND recovery.completed_at IS NOT NULL
                  AND recovery.run_fencing_token IS NOT NULL
                  AND recovery.admission_fencing_token IS NOT NULL
                  AND recovery.dispatch_generation IS NOT NULL
                """, Integer.class, runId, target, runtimeId, executionId, signal.name());
        return count != null && count == 1;
    }

    private boolean cancellationRequested(UUID runId) {
        Boolean requested = jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM outbox_event
                  WHERE aggregate_id=? AND event_type='run.cancel')
                """, Boolean.class, runId);
        return Boolean.TRUE.equals(requested);
    }

    private static void require(UUID runId, UUID runtimeId, String executionId, Instant observedAt) {
        if (runId == null || runtimeId == null || observedAt == null || executionId == null || executionId.isBlank()
                || executionId.length() > 255 || executionId.codePoints().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("invalid-runtime-recovery-identity");
    }

    private static OffsetDateTime at(Instant value) { return value.atOffset(ZoneOffset.UTC); }

    private static String jsonEscape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\b", "\\b").replace("\f", "\\f")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
    }

    private record RunLock(String status, String executionId, boolean resultPresent) { }
    public record CapabilityLock(long runFence, long admissionFence, long generation) { }
}
