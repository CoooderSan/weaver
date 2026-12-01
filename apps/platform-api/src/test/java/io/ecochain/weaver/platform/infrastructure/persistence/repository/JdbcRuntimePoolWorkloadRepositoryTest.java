package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import io.ecochain.weaver.platform.domain.model.RuntimePoolState;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.ResultSet;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Runtime 池绑定 JDBC 适配器单测
 */
class JdbcRuntimePoolWorkloadRepositoryTest {
    private static final Instant NOW = Instant.parse("2026-10-31T03:00:00Z");
    private static final UUID RUNTIME = UUID.fromString("cccccccc-3333-4333-8333-333333333333");

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final JdbcRuntimePoolWorkloadRepository repository = new JdbcRuntimePoolWorkloadRepository(jdbc);

    @Test
    @SuppressWarnings("unchecked")
    void listAndFindMapWorkloadRows() throws Exception {
        ResultSet rs = row();
        when(jdbc.query(anyString(), any(RowMapper.class))).thenAnswer(invocation ->
                List.of(invocation.getArgument(1, RowMapper.class).mapRow(rs, 0)));
        when(jdbc.query(anyString(), any(RowMapper.class), eq(RUNTIME))).thenAnswer(invocation ->
                List.of(invocation.getArgument(1, RowMapper.class).mapRow(rs, 0)));

        assertThat(repository.listAll()).hasSize(1)
                .first()
                .extracting(w -> w.runtimeId(), w -> w.poolState(), w -> w.warmReplicas())
                .containsExactly(RUNTIME, RuntimePoolState.WARM, 2);
        assertThat(repository.findByRuntimeId(RUNTIME)).isPresent();
    }

    @Test
    @SuppressWarnings("unchecked")
    void findEmptyAndHasLiveRunsNullSafe() {
        // I6：非终态 Run（QUEUED/DISPATCHING/RUNNING）存在时 hasLiveRuns=true，禁止 drain
        when(jdbc.query(anyString(), any(RowMapper.class), eq(RUNTIME))).thenReturn(List.of());
        when(jdbc.queryForObject(anyString(), eq(Boolean.class), eq(RUNTIME))).thenReturn(true, (Boolean) null);

        assertThat(repository.findByRuntimeId(RUNTIME)).isEmpty();
        assertThat(repository.hasLiveRuns(RUNTIME)).isTrue();
        assertThat(repository.hasLiveRuns(RUNTIME)).isFalse();
    }

    @Test
    void updatePoolStateBindsStorageValue() {
        repository.updatePoolState(RUNTIME, RuntimePoolState.COLD, NOW);
        verify(jdbc).update(anyString(), eq("cold"),
                eq(OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC)), eq(RUNTIME));
    }

    private static ResultSet row() throws Exception {
        ResultSet rs = mock(ResultSet.class);
        when(rs.getObject("runtime_id", UUID.class)).thenReturn(RUNTIME);
        when(rs.getString("namespace")).thenReturn("weaver");
        when(rs.getString("deployment_name")).thenReturn("pi-durable-host");
        when(rs.getString("hpa_name")).thenReturn("pi-durable-host");
        when(rs.getInt("warm_replicas")).thenReturn(2);
        when(rs.getString("pool_state")).thenReturn("warm");
        when(rs.getInt("idle_ttl_seconds")).thenReturn(1800);
        when(rs.getObject("updated_at", OffsetDateTime.class))
                .thenReturn(OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC));
        return rs;
    }
}
