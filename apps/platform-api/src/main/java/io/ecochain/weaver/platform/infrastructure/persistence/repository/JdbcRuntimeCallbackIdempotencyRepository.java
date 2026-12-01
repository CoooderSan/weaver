package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import io.ecochain.weaver.platform.application.RuntimeCallbackIdempotencyRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.UUID;

@Repository
public class JdbcRuntimeCallbackIdempotencyRepository implements RuntimeCallbackIdempotencyRepository {
    private final JdbcTemplate jdbc;

    public JdbcRuntimeCallbackIdempotencyRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Claim claim(UUID runId, String operation, String key, String requestHash) {
        int inserted = jdbc.update("""
                INSERT INTO runtime_callback_command(run_id, operation, idempotency_key, request_hash, created_at)
                VALUES (?, ?, ?, ?, CURRENT_TIMESTAMP)
                ON CONFLICT (run_id, operation, idempotency_key) DO NOTHING
                """, runId, operation, key, requestHash);
        String stored = jdbc.queryForObject("""
                SELECT request_hash FROM runtime_callback_command
                WHERE run_id=? AND operation=? AND idempotency_key=?
                """, String.class, runId, operation, key);
        if (stored == null) throw new IllegalStateException("callback idempotency claim did not produce a row");
        if (inserted == 1) return Claim.NEW;
        return stored.equals(requestHash) ? Claim.REPLAY : Claim.CONFLICT;
    }
}
