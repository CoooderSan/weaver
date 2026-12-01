package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import io.ecochain.weaver.platform.domain.repository.ControlPlaneLeaseRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;

/**
 * 控制面租约的 PostgreSQL 实现（CAS：过期可抢，未过期仅 owner 可续）
 */
@Repository
public class JdbcControlPlaneLeaseRepository implements ControlPlaneLeaseRepository {
    private final JdbcTemplate jdbc;

    public JdbcControlPlaneLeaseRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean tryAcquire(String leaseKey, String owner, Duration ttl, Instant now) {
        Objects.requireNonNull(leaseKey, "leaseKey");
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(ttl, "ttl");
        Objects.requireNonNull(now, "now");
        if (ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("ttl must be positive");
        }
        Instant expires = now.plus(ttl);
        // 插入；冲突时仅「已过期可抢」或「同 owner 续租」，禁止双写双缩
        int updated = jdbc.update("""
                INSERT INTO control_plane_lease(lease_key, owner, expires_at)
                VALUES (?,?,?)
                ON CONFLICT (lease_key) DO UPDATE
                  SET owner = EXCLUDED.owner,
                      expires_at = EXCLUDED.expires_at
                  WHERE control_plane_lease.expires_at < ?
                     OR control_plane_lease.owner = EXCLUDED.owner
                """, leaseKey, owner, at(expires), at(now));
        if (updated == 1) {
            return true;
        }
        Boolean held = jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM control_plane_lease WHERE lease_key=? AND owner=? AND expires_at>?)",
                Boolean.class, leaseKey, owner, at(now));
        return Boolean.TRUE.equals(held);
    }

    @Override
    public boolean heartbeat(String leaseKey, String owner, Duration ttl, Instant now) {
        Objects.requireNonNull(leaseKey, "leaseKey");
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(ttl, "ttl");
        Objects.requireNonNull(now, "now");
        if (ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("ttl must be positive");
        }
        int updated = jdbc.update("""
                UPDATE control_plane_lease
                   SET expires_at=?
                 WHERE lease_key=? AND owner=? AND expires_at>?
                """, at(now.plus(ttl)), leaseKey, owner, at(now));
        return updated == 1;
    }

    private static OffsetDateTime at(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
