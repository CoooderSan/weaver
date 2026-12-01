package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import io.ecochain.weaver.platform.application.runtime.RuntimeAdmissionGate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

@Repository
public class JdbcRuntimeAdmissionGate implements RuntimeAdmissionGate {
    private final JdbcTemplate jdbc;

    private record ExistingCapability(long runFencingToken, long admissionFencingToken,
                                      long dispatchGeneration, String state) { }

    private record PriorCapability(long admissionFencingToken, long dispatchGeneration,
                                   String state) { }

    public JdbcRuntimeAdmissionGate(JdbcTemplate jdbc) {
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
        if (runtimeId == null || runId == null || runFencingToken < 1) return Optional.empty();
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
