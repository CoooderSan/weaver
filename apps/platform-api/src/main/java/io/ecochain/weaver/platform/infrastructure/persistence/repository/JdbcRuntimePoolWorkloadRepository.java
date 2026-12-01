package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import io.ecochain.weaver.platform.domain.model.RuntimePoolState;
import io.ecochain.weaver.platform.domain.repository.RuntimePoolWorkloadRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Runtime 池工作负载绑定 JDBC 实现
 */
@Repository
public class JdbcRuntimePoolWorkloadRepository implements RuntimePoolWorkloadRepository {
    private static final String RUNTIME_ID = "runtimeId";

    private final JdbcTemplate jdbc;

    /**
     * @param jdbc JDBC；不可空
     */
    public JdbcRuntimePoolWorkloadRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<Workload> listAll() {
        return jdbc.query("SELECT * FROM runtime_pool_workload ORDER BY runtime_id", this::map);
    }

    @Override
    public Optional<Workload> findByRuntimeId(UUID runtimeId) {
        Objects.requireNonNull(runtimeId, RUNTIME_ID);
        return jdbc.query("SELECT * FROM runtime_pool_workload WHERE runtime_id=?", this::map, runtimeId)
                .stream().findFirst();
    }

    @Override
    public void updatePoolState(UUID runtimeId, RuntimePoolState state, Instant now) {
        Objects.requireNonNull(runtimeId, RUNTIME_ID);
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(now, "now");
        jdbc.update("UPDATE runtime_pool_workload SET pool_state=?, updated_at=? WHERE runtime_id=?",
                state.toStorage(), at(now), runtimeId);
    }

    @Override
    public boolean hasLiveRuns(UUID runtimeId) {
        Objects.requireNonNull(runtimeId, RUNTIME_ID);
        Boolean live = jdbc.queryForObject("""
                SELECT EXISTS(
                    SELECT 1 FROM platform_run
                     WHERE runtime_id=? AND status IN ('QUEUED','DISPATCHING','RUNNING'))
                """, Boolean.class, runtimeId);
        return Boolean.TRUE.equals(live);
    }

    private Workload map(ResultSet rs, int row) throws SQLException {
        return new Workload(
                rs.getObject("runtime_id", UUID.class),
                rs.getString("namespace"),
                rs.getString("deployment_name"),
                rs.getString("hpa_name"),
                rs.getInt("warm_replicas"),
                RuntimePoolState.fromStorage(rs.getString("pool_state")),
                rs.getInt("idle_ttl_seconds"),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private static OffsetDateTime at(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
