package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import io.ecochain.weaver.platform.domain.repository.RuntimeHostLineageRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Runtime host lineage 平台投影；冲突时以平台既有值为准
 */
@Repository
public class JdbcRuntimeHostLineageRepository implements RuntimeHostLineageRepository {
    private final JdbcTemplate jdbc;

    public JdbcRuntimeHostLineageRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<UUID> find(UUID runtimeId) {
        Objects.requireNonNull(runtimeId, "runtimeId");
        return jdbc.query("SELECT host_state_lineage_id FROM runtime_host_lineage WHERE runtime_id=?",
                (rs, row) -> rs.getObject(1, UUID.class), runtimeId).stream().findFirst();
    }

    @Override
    public UUID upsertCanonical(UUID runtimeId, UUID proposed, Instant now) {
        Objects.requireNonNull(runtimeId, "runtimeId");
        Objects.requireNonNull(proposed, "proposed");
        Objects.requireNonNull(now, "now");
        // ON CONFLICT DO NOTHING：平台首次钉死后不可被新生 emptyDir 覆盖
        jdbc.update("""
                INSERT INTO runtime_host_lineage(runtime_id, host_state_lineage_id, updated_at)
                VALUES (?,?,?)
                ON CONFLICT (runtime_id) DO NOTHING
                """, runtimeId, proposed, at(now));
        return find(runtimeId).orElseThrow(() -> new IllegalStateException("host lineage upsert missing"));
    }

    private static OffsetDateTime at(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
