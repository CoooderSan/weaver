package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * host lineage 平台投影 JDBC 适配器单测
 */
class JdbcRuntimeHostLineageRepositoryTest {
    private static final Instant NOW = Instant.parse("2026-10-31T05:00:00Z");
    private static final UUID RUNTIME = UUID.fromString("dddddddd-4444-4444-8444-444444444444");
    private static final UUID LINEAGE = UUID.fromString("eeeeeeee-5555-4555-8555-555555555555");

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final JdbcRuntimeHostLineageRepository repository = new JdbcRuntimeHostLineageRepository(jdbc);

    @Test
    @SuppressWarnings("unchecked")
    void findReturnsMappedLineageOrEmpty() {
        when(jdbc.query(anyString(), any(RowMapper.class), eq(RUNTIME)))
                .thenReturn(List.of(LINEAGE))
                .thenReturn(List.of());

        assertThat(repository.find(RUNTIME)).contains(LINEAGE);
        assertThat(repository.find(RUNTIME)).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void upsertCanonicalInsertsThenReadsAuthoritativeValue() {
        when(jdbc.update(anyString(), eq(RUNTIME), eq(LINEAGE),
                eq(OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC)))).thenReturn(1);
        when(jdbc.query(anyString(), any(RowMapper.class), eq(RUNTIME))).thenReturn(List.of(LINEAGE));

        assertThat(repository.upsertCanonical(RUNTIME, LINEAGE, NOW)).isEqualTo(LINEAGE);
        verify(jdbc).update(anyString(), eq(RUNTIME), eq(LINEAGE),
                eq(OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC)));
    }

    @Test
    @SuppressWarnings("unchecked")
    void upsertCanonicalFailsLoudlyWhenRowMissingAfterInsert() {
        when(jdbc.update(anyString(), any(), any(), any())).thenReturn(0);
        when(jdbc.query(anyString(), any(RowMapper.class), eq(RUNTIME))).thenReturn(List.of());

        assertThatThrownBy(() -> repository.upsertCanonical(RUNTIME, LINEAGE, NOW))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("missing");
    }
}
