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
 * 准入回执平台投影 JDBC 适配器单测
 */
class JdbcRuntimeHostAdmissionReceiptRepositoryTest {
    private static final Instant NOW = Instant.parse("2026-11-03T01:00:00Z");
    private static final Instant ADMITTED = Instant.parse("2026-11-03T00:59:00Z");
    private static final UUID RUNTIME = UUID.fromString("aaaaaaaa-1111-4111-8111-aaaaaaaaaaaa");
    private static final UUID REVISION = UUID.fromString("bbbbbbbb-2222-4222-8222-bbbbbbbbbbbb");
    private static final String RECEIPT = "{\"admittedAt\":\"2026-11-03T00:59:00Z\"}";

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final JdbcRuntimeHostAdmissionReceiptRepository repository =
            new JdbcRuntimeHostAdmissionReceiptRepository(jdbc);

    @Test
    @SuppressWarnings("unchecked")
    void findReturnsMappedReceiptOrEmpty() {
        when(jdbc.query(anyString(), any(RowMapper.class), eq(RUNTIME), eq(REVISION)))
                .thenReturn(List.of(RECEIPT))
                .thenReturn(List.of());

        assertThat(repository.find(RUNTIME, REVISION)).contains(RECEIPT);
        assertThat(repository.find(RUNTIME, REVISION)).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void upsertCanonicalInsertsThenReadsAuthoritativeValue() {
        when(jdbc.update(anyString(), eq(RUNTIME), eq(REVISION), eq(RECEIPT),
                eq(OffsetDateTime.ofInstant(ADMITTED, ZoneOffset.UTC)),
                eq(OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC)))).thenReturn(1);
        when(jdbc.query(anyString(), any(RowMapper.class), eq(RUNTIME), eq(REVISION)))
                .thenReturn(List.of(RECEIPT));

        assertThat(repository.upsertCanonical(RUNTIME, REVISION, RECEIPT, ADMITTED, NOW)).isEqualTo(RECEIPT);
        verify(jdbc).update(anyString(), eq(RUNTIME), eq(REVISION), eq(RECEIPT),
                eq(OffsetDateTime.ofInstant(ADMITTED, ZoneOffset.UTC)),
                eq(OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC)));
    }

    @Test
    @SuppressWarnings("unchecked")
    void upsertCanonicalFailsLoudlyWhenRowMissingAfterInsert() {
        when(jdbc.update(anyString(), any(), any(), any(), any(), any())).thenReturn(0);
        when(jdbc.query(anyString(), any(RowMapper.class), eq(RUNTIME), eq(REVISION))).thenReturn(List.of());

        assertThatThrownBy(() -> repository.upsertCanonical(RUNTIME, REVISION, RECEIPT, ADMITTED, NOW))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("missing");
    }
}
