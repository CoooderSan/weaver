package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import io.ecochain.weaver.platform.domain.model.ReleaseReadinessIdentity;
import io.ecochain.weaver.platform.domain.repository.ReleaseReadinessRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

@Repository
public class JdbcReleaseReadinessRepository implements ReleaseReadinessRepository {
    private final JdbcTemplate jdbc;

    public JdbcReleaseReadinessRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void markReady(ReleaseReadinessIdentity identity, String receiptDigest, Instant readyAt) {
        jdbc.update("""
                INSERT INTO runtime_release_readiness(runtime_release_digest,artifact_digest,receipt_digest,ready_at)
                VALUES (?,?,?,?)
                ON CONFLICT (runtime_release_digest,artifact_digest)
                DO UPDATE SET receipt_digest=EXCLUDED.receipt_digest, ready_at=EXCLUDED.ready_at
                """, identity.runtimeReleaseDigest(), identity.artifactDigest(), receiptDigest, at(readyAt));
    }

    @Override
    public boolean isReady(ReleaseReadinessIdentity identity) {
        Boolean ready = jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM runtime_release_readiness
                              WHERE runtime_release_digest=? AND artifact_digest=?)
                """, Boolean.class, identity.runtimeReleaseDigest(), identity.artifactDigest());
        return Boolean.TRUE.equals(ready);
    }

    @Override
    public Optional<Instant> readyAt(ReleaseReadinessIdentity identity) {
        return jdbc.query("""
                SELECT ready_at FROM runtime_release_readiness
                WHERE runtime_release_digest=? AND artifact_digest=?
                """, (rs, row) -> {
                    OffsetDateTime value = rs.getObject("ready_at", OffsetDateTime.class);
                    return value == null ? null : value.toInstant();
                }, identity.runtimeReleaseDigest(), identity.artifactDigest()).stream().findFirst();
    }

    private static OffsetDateTime at(Instant instant) {
        return OffsetDateTime.ofInstant(instant.truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC);
    }
}
