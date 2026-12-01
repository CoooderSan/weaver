package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import io.ecochain.weaver.platform.domain.model.ReleaseReadinessIdentity;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.ResultSet;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit coverage for the SQL adapter itself: statement shape, argument binding and row
 * mapping. The SQL's real behaviour is proven by
 * JdbcReleaseReadinessRepositoryIntegrationTest against Postgres; this test
 * keeps the adapter's own logic covered where a database is unavailable.
 */
class JdbcReleaseReadinessRepositoryTest {
    private static final String RELEASE = "sha256:" + "a".repeat(64);
    private static final String ARTIFACT = "sha256:" + "b".repeat(64);
    private static final Instant NOW = Instant.parse("2026-10-20T00:00:00Z");

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final JdbcReleaseReadinessRepository repository = new JdbcReleaseReadinessRepository(jdbc);
    private final ReleaseReadinessIdentity identity = new ReleaseReadinessIdentity(RELEASE, ARTIFACT);

    @Test
    void markReadyUpsertsTheReleaseTupleAndBindsTheTimestamp() {
        repository.markReady(identity, "sha256:" + "c".repeat(64), NOW);

        verify(jdbc).update(anyString(), eq(RELEASE), eq(ARTIFACT), eq("sha256:" + "c".repeat(64)),
                eq(java.time.OffsetDateTime.ofInstant(NOW, java.time.ZoneOffset.UTC)));
    }

    @Test
    void isReadyUsesTheExistenceQueryAndTreatsNullAsNotReady() {
        when(jdbc.queryForObject(anyString(), eq(Boolean.class), eq(RELEASE), eq(ARTIFACT))).thenReturn(true);
        assertThat(repository.isReady(identity)).isTrue();

        when(jdbc.queryForObject(anyString(), eq(Boolean.class), eq(RELEASE), eq(ARTIFACT))).thenReturn(null);
        assertThat(repository.isReady(identity)).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void readyAtMapsTheStoredTimestamp() throws Exception {
        ResultSet rows = mock(ResultSet.class);
        when(rows.getObject("ready_at", java.time.OffsetDateTime.class))
                .thenReturn(java.time.OffsetDateTime.ofInstant(NOW, java.time.ZoneOffset.UTC));
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class)))
                .thenAnswer(invocation -> {
                    RowMapper<Instant> mapper = invocation.getArgument(1);
                    return List.of(mapper.mapRow(rows, 0));
                });

        Optional<Instant> readyAt = repository.readyAt(identity);
        assertThat(readyAt).contains(NOW);
    }

    @Test
    @SuppressWarnings("unchecked")
    void readyAtIsEmptyWhenNoRowMatches() {
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenReturn(List.of());
        assertThat(repository.readyAt(identity)).isEmpty();
    }
}
