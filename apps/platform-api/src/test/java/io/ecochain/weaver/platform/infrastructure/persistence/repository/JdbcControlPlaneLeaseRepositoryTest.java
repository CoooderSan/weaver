package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 控制面租约 JDBC 适配器单测：抢占/续租/非法 TTL
 */
class JdbcControlPlaneLeaseRepositoryTest {
    private static final Instant NOW = Instant.parse("2026-10-31T04:00:00Z");

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final JdbcControlPlaneLeaseRepository repository = new JdbcControlPlaneLeaseRepository(jdbc);

    @Test
    void tryAcquireSucceedsOnSingleRowUpdate() {
        when(jdbc.update(anyString(), any(), any(), any(), any())).thenReturn(1);

        assertThat(repository.tryAcquire("k", "owner", Duration.ofSeconds(30), NOW)).isTrue();
    }

    @Test
    void tryAcquireFallsBackToOwnerHeldCheck() {
        when(jdbc.update(anyString(), any(), any(), any(), any())).thenReturn(0);
        when(jdbc.queryForObject(anyString(), eq(Boolean.class), eq("k"), eq("owner"), any()))
                .thenReturn(true, (Boolean) null);

        assertThat(repository.tryAcquire("k", "owner", Duration.ofSeconds(30), NOW)).isTrue();
        assertThat(repository.tryAcquire("k", "owner", Duration.ofSeconds(30), NOW)).isFalse();
    }

    @Test
    void heartbeatRequiresOwningUnexpiredRow() {
        when(jdbc.update(anyString(), any(), any(), any(), any())).thenReturn(1, 0);

        assertThat(repository.heartbeat("k", "owner", Duration.ofSeconds(30), NOW)).isTrue();
        assertThat(repository.heartbeat("k", "owner", Duration.ofSeconds(30), NOW)).isFalse();
    }

    @Test
    void rejectsNonPositiveTtl() {
        Duration zero = Duration.ZERO;
        Duration negative = Duration.ofSeconds(-1);
        assertThatThrownBy(() -> repository.tryAcquire("k", "o", zero, NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> repository.heartbeat("k", "o", negative, NOW))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void tryAcquireBindsExpiryInUtc() {
        when(jdbc.update(anyString(), eq("k"), eq("owner"),
                eq(OffsetDateTime.ofInstant(NOW.plusSeconds(30), ZoneOffset.UTC)),
                eq(OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC)))).thenReturn(1);

        assertThat(repository.tryAcquire("k", "owner", Duration.ofSeconds(30), NOW)).isTrue();
    }
}
