package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import io.ecochain.weaver.platform.application.runtime.RuntimeAdmissionGate;
import io.ecochain.weaver.platform.application.invocation.RunBecameTerminal;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

@Repository
public class JdbcRuntimeAdmissionGate implements RuntimeAdmissionGate {
    private final JdbcTemplate jdbc;
    private final ApplicationEventPublisher events;

    private record ExistingCapability(long runFencingToken, long admissionFencingToken,
                                      long dispatchGeneration, String state) { }

    private record PriorCapability(long admissionFencingToken, long dispatchGeneration,
                                   String state) { }

    public JdbcRuntimeAdmissionGate(JdbcTemplate jdbc, ApplicationEventPublisher events) {
        this.events = events;
        this.jdbc = jdbc;
    }

    @Override
    public State state(UUID runtimeId) {
        if (runtimeId == null) return State.BLOCKED;
        return jdbc.query("""
                        SELECT CASE
                          WHEN admission.admission_state IS NOT NULL THEN admission.admission_state
                          WHEN EXISTS (
                            SELECT 1 FROM runtime_installed_agent installed
                            WHERE installed.runtime_id=runtime.id
                          ) OR EXISTS (
                            SELECT 1 FROM runtime_installation_job job
                            WHERE job.runtime_id=runtime.id
                          ) OR EXISTS (
                            SELECT 1 FROM runtime_catalog_generation generation
                            WHERE generation.runtime_id=runtime.id
                          ) THEN 'BLOCKED'
                          ELSE 'OPEN'
                        END
                        FROM runtime_registration runtime
                        LEFT JOIN runtime_execution_admission admission ON admission.runtime_id=runtime.id
                        WHERE runtime.id=?
                        """,
                (rs, ignored) -> State.valueOf(rs.getString(1)), runtimeId)
                .stream().findFirst().orElse(State.BLOCKED);
    }

    @Override
    @Transactional
    public Optional<Acquisition> acquire(UUID runtimeId, UUID runId, long runFencingToken) {
        return acquireClaimed(runtimeId, runId, runFencingToken, null, null);
    }

    @Override
    @Transactional
    public Optional<Acquisition> acquireClaimed(UUID runtimeId, UUID runId, long runFencingToken, String owner, Instant now) {
        if (runtimeId == null || runId == null || runFencingToken < 1) return Optional.empty();
        var claim = jdbc.query("""
                SELECT lease_owner,lease_expires_at FROM platform_run
                WHERE id=? AND runtime_id=? AND fencing_token=? AND status='DISPATCHING' FOR UPDATE
                """, (rs,i) -> owner == null || (owner.equals(rs.getString(1))
                        && rs.getTimestamp(2) != null && rs.getTimestamp(2).toInstant().isAfter(now)),
                runId, runtimeId, runFencingToken);
        if (claim.isEmpty() || !claim.getFirst()) return Optional.empty();
        var runtimeRows = jdbc.query("SELECT id FROM runtime_registration WHERE id=? FOR UPDATE",
                (rs, ignored) -> rs.getObject(1), runtimeId);
        if (runtimeRows.isEmpty()) return Optional.empty();
        var rows = jdbc.query("SELECT admission_state,fencing_token FROM runtime_execution_admission WHERE runtime_id=? FOR UPDATE",
                (rs, ignored) -> new Object[]{rs.getString(1), rs.getLong(2)}, runtimeId);
        if (!rows.isEmpty() && !"OPEN".equals(rows.getFirst()[0])) return Optional.empty();
        if (rows.isEmpty()) {
            var managed = jdbc.queryForObject("""
                    SELECT EXISTS (
                      SELECT 1 FROM runtime_installed_agent WHERE runtime_id=?
                    ) OR EXISTS (
                      SELECT 1 FROM runtime_installation_job WHERE runtime_id=?
                    ) OR EXISTS (
                      SELECT 1 FROM runtime_catalog_generation WHERE runtime_id=?
                    )
                    """, Boolean.class, runtimeId, runtimeId, runtimeId);
            if (Boolean.TRUE.equals(managed)) return Optional.empty();
        }
        var existing = jdbc.query("""
                SELECT run_fencing_token,admission_fencing_token,dispatch_generation,state
                FROM runtime_dispatch_capability
                WHERE runtime_id=? AND run_id=? AND state='UNKNOWN'
                FOR UPDATE
                """, (rs, ignored) -> new ExistingCapability(
                        rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getString(4)), runtimeId, runId);
        if (!existing.isEmpty()) {
            ExistingCapability stored = existing.getFirst();
            long storedRunFence = stored.runFencingToken();
            long storedAdmissionFence = stored.admissionFencingToken();
            if (storedRunFence != runFencingToken
                    || storedAdmissionFence != (rows.isEmpty() ? 0L : (Long) rows.getFirst()[1])) {
                return Optional.empty();
            }
            return Optional.of(new Acquisition(
                    new Capability(runtimeId, runId, runFencingToken, storedAdmissionFence,
                            stored.dispatchGeneration()), false));
        }
        long fence = rows.isEmpty() ? 0L : (Long) rows.getFirst()[1];
        var prior = jdbc.query("""
                SELECT admission_fencing_token,dispatch_generation,state
                FROM runtime_dispatch_capability
                WHERE runtime_id=? AND run_id=? AND run_fencing_token=?
                FOR UPDATE
                """, (rs, ignored) -> new PriorCapability(
                        rs.getLong(1), rs.getLong(2), rs.getString(3)),
                runtimeId, runId, runFencingToken);
        if (!prior.isEmpty()) {
            PriorCapability stored = prior.getFirst();
            long storedAdmissionFence = stored.admissionFencingToken();
            if (!"RELEASED".equals(stored.state()) || storedAdmissionFence != fence) {
                return Optional.empty();
            }
            int reacquired = jdbc.update("""
                    UPDATE runtime_dispatch_capability
                    SET state='UNKNOWN',acquired_at=clock_timestamp(),settled_at=NULL
                        ,dispatch_generation=dispatch_generation + 1
                    WHERE runtime_id=? AND run_id=? AND run_fencing_token=?
                      AND admission_fencing_token=? AND state='RELEASED'
                    """, runtimeId, runId, runFencingToken, fence);
            if (reacquired != 1) return Optional.empty();
            return Optional.of(new Acquisition(
                    new Capability(runtimeId, runId, runFencingToken, fence,
                            stored.dispatchGeneration() + 1), true));
        }
        jdbc.update("""
                INSERT INTO runtime_dispatch_capability(runtime_id,run_id,run_fencing_token,admission_fencing_token,state,acquired_at)
                VALUES(?,?,?,?, 'UNKNOWN',clock_timestamp())
                """, runtimeId, runId, runFencingToken, fence);
        return Optional.of(new Acquisition(new Capability(runtimeId, runId, runFencingToken, fence, 1), true));
    }

    @Override
    @Transactional
    public boolean rejectBeforeAcceptance(Capability capability, String owner, long expectedVersion, Instant now) {
        // Lock the Run first, as for callback/recovery. A 422 only proves the current attempt.
        // A missing fence, an accepted execution or an UNKNOWN predecessor must block rejection.
        var run = jdbc.query("""
                SELECT id FROM platform_run WHERE id=? AND runtime_id=? AND status='DISPATCHING'
                  AND lease_owner=? AND fencing_token=? AND state_version=? AND lease_expires_at>?
                  AND session_id IS NULL AND execution_id IS NULL AND result IS NULL FOR UPDATE
                """, (rs, ignored) -> rs.getObject(1), capability.runId(), capability.runtimeId(),
                owner, capability.runFencingToken(), expectedVersion, now.atOffset(ZoneOffset.UTC));
        if (run.isEmpty()) return false;
        var attempts = jdbc.query("""
                SELECT run_fencing_token,admission_fencing_token,dispatch_generation,state
                FROM runtime_dispatch_capability WHERE runtime_id=? AND run_id=?
                ORDER BY run_fencing_token FOR UPDATE
                """, (rs, ignored) -> new ExistingCapability(rs.getLong(1), rs.getLong(2), rs.getLong(3),
                rs.getString(4)), capability.runtimeId(), capability.runId());
        long unsent = jdbc.queryForObject("""
                SELECT count(*) FROM runtime_unsent_claim u
                WHERE run_id=? AND run_fencing_token BETWEEN 1 AND ? - 1
                  AND NOT EXISTS (SELECT 1 FROM runtime_dispatch_capability c WHERE c.run_id=u.run_id
                    AND c.run_fencing_token=u.run_fencing_token)
                """, Long.class, capability.runId(), capability.runFencingToken());
        if (attempts.isEmpty() || attempts.size() + unsent != capability.runFencingToken()) return false;
        for (int i = 0; i < attempts.size() - 1; i++) {
            if (!"RELEASED".equals(attempts.get(i).state())) return false;
        }
        ExistingCapability current = attempts.getLast();
        if (!"UNKNOWN".equals(current.state()) || current.runFencingToken() != capability.runFencingToken()
                || current.admissionFencingToken() != capability.admissionFencingToken()
                || current.dispatchGeneration() != capability.dispatchGeneration()) return false;

        int rejected = jdbc.update("""
                UPDATE platform_run SET status='FAILED', state_version=state_version+1,
                  updated_at=?, lease_owner=NULL, lease_expires_at=NULL
                WHERE id=? AND NOT EXISTS (SELECT 1 FROM run_event WHERE run_id=platform_run.id)
                  AND NOT EXISTS (SELECT 1 FROM run_result WHERE run_id=platform_run.id)
                  AND NOT EXISTS (SELECT 1 FROM runtime_execution_recovery
                      WHERE run_id=platform_run.id AND execution_accepted)
                """, now.atOffset(ZoneOffset.UTC), capability.runId());
        if (rejected != 1) return false;
        settle(capability, Settlement.REJECTED_BEFORE_SIDE_EFFECT);
        events.publishEvent(new RunBecameTerminal(capability.runId()));
        return true;
    }

    @Override
    @Transactional
    public void settle(Capability capability, Settlement settlement) {
        if (capability == null || settlement == null) return;
        int changed = jdbc.update("""
                UPDATE runtime_dispatch_capability SET state=?,settled_at=clock_timestamp()
                WHERE runtime_id=? AND run_id=? AND run_fencing_token=? AND admission_fencing_token=?
                  AND dispatch_generation=? AND state='UNKNOWN'
                """, settlement == Settlement.ACCEPTED ? "SETTLED" : "RELEASED",
                capability.runtimeId(), capability.runId(), capability.runFencingToken(),
                capability.admissionFencingToken(), capability.dispatchGeneration());
        if (changed != 1) throw new IllegalStateException("runtime dispatch capability settlement conflict");
    }
}
