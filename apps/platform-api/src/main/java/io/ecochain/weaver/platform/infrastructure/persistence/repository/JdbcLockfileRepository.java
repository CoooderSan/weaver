package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import io.ecochain.weaver.platform.domain.model.LockContribution;
import io.ecochain.weaver.platform.domain.model.LockEventRecord;
import io.ecochain.weaver.platform.domain.model.LockEventType;
import io.ecochain.weaver.platform.domain.model.LockFailureCode;
import io.ecochain.weaver.platform.domain.model.LockQueueStatus;
import io.ecochain.weaver.platform.domain.model.LockReadyVersion;
import io.ecochain.weaver.platform.domain.model.LockSourceKind;
import io.ecochain.weaver.platform.domain.model.LockState;
import io.ecochain.weaver.platform.domain.repository.LockfileRepository;
import org.springframework.dao.DuplicateKeyException;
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

/**
 * JDBC 实现 lockfile 四张核心表加 snapshot；事件只写 lock_event
 */
@Repository
public class JdbcLockfileRepository implements LockfileRepository {
    private static final String COL_VERSION = "version";
    private static final String COL_STATE_DIGEST = "state_digest";
    private static final String COL_CREATED_AT = "created_at";

    private final JdbcTemplate jdbc;

    /**
     * @param jdbc Spring JDBC；不可空
     */
    public JdbcLockfileRepository(JdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
    }

    @Override
    public void lockExclusive() {
        // 与 outbox 发号无关的事务锁，串行化并集与 lockVersion 分配
        jdbc.query("SELECT pg_advisory_xact_lock(32, 1)", rs -> null);
    }

    @Override
    public Optional<LockContribution> findContribution(LockSourceKind sourceKind, String sourceId, String version) {
        Objects.requireNonNull(sourceKind, "sourceKind");
        List<LockContribution> rows = jdbc.query("""
                SELECT source_kind, source_id, version, lockfile_text, contribution_digest, created_at
                FROM lock_contribution
                WHERE source_kind=? AND source_id=? AND version=?
                """, (rs, row) -> contribution(rs), sourceKind.wire(), sourceId, version);
        return rows.stream().findFirst();
    }

    @Override
    public boolean insertContribution(LockContribution contribution) {
        Objects.requireNonNull(contribution, "contribution");
        try {
            int rows = jdbc.update("""
                    INSERT INTO lock_contribution(
                        source_kind, source_id, version, lockfile_text, contribution_digest, created_at)
                    VALUES (?,?,?,?,?,?)
                    """, contribution.sourceKind().wire(), contribution.sourceId(), contribution.version(),
                    contribution.lockfileText(), contribution.contributionDigest(), at(contribution.createdAt()));
            return rows == 1;
        } catch (DuplicateKeyException duplicate) {
            return false;
        }
    }

    @Override
    public List<LockContribution> listContributions() {
        return jdbc.query("""
                SELECT source_kind, source_id, version, lockfile_text, contribution_digest, created_at
                FROM lock_contribution
                ORDER BY id ASC
                """, (rs, row) -> contribution(rs));
    }

    @Override
    public Optional<LockState> findState() {
        List<LockState> rows = jdbc.query("""
                SELECT state_digest, content, status, last_ready_version, build_attempts, last_failure_code, updated_at
                FROM lock_state WHERE id=1
                """, (rs, row) -> state(rs));
        return rows.stream().findFirst();
    }

    @Override
    public void upsertState(LockState state) {
        Objects.requireNonNull(state, "state");
        jdbc.update("""
                INSERT INTO lock_state(
                    id, state_digest, content, status, last_ready_version, build_attempts, last_failure_code, updated_at)
                VALUES (1,?,?,?,?,?,?,?)
                ON CONFLICT (id) DO UPDATE SET
                    state_digest=EXCLUDED.state_digest,
                    content=EXCLUDED.content,
                    status=EXCLUDED.status,
                    last_ready_version=EXCLUDED.last_ready_version,
                    build_attempts=EXCLUDED.build_attempts,
                    last_failure_code=EXCLUDED.last_failure_code,
                    updated_at=EXCLUDED.updated_at
                """, state.stateDigest(), state.content(), state.status().wire(), state.lastReadyVersion(),
                state.buildAttempts(),
                state.lastFailureCode() == null ? null : state.lastFailureCode().wire(),
                at(state.updatedAt()));
    }

    @Override
    public void upsertSnapshot(String stateDigest, String content, Instant now) {
        int inserted = jdbc.update("""
                INSERT INTO lock_snapshot(state_digest, content, created_at)
                VALUES (?,?,?)
                ON CONFLICT (state_digest) DO NOTHING
                """, stateDigest, content, at(now));
        if (inserted == 0) {
            jdbc.update("""
                    INSERT INTO lock_snapshot_repair(state_digest, content, created_at)
                    SELECT state_digest, ?, ? FROM lock_snapshot WHERE state_digest=? AND content<>?
                    ON CONFLICT (state_digest) DO NOTHING
                    """, content, at(now), stateDigest, content);
        }
    }

    @Override
    public Optional<String> findSnapshot(String stateDigest) {
        List<String> rows = jdbc.query("""
                SELECT COALESCE(r.content, s.content) FROM lock_snapshot s
                LEFT JOIN lock_snapshot_repair r USING (state_digest) WHERE s.state_digest=?
                """,
                (rs, row) -> rs.getString(1), stateDigest);
        return rows.stream().findFirst();
    }

    @Override
    public long nextVersion() {
        Long version = jdbc.queryForObject("SELECT nextval('lock_version_seq')", Long.class);
        if (version == null) {
            throw new IllegalStateException("lock_version_seq returned null");
        }
        return version;
    }

    @Override
    public void insertVersion(LockReadyVersion version) {
        Objects.requireNonNull(version, COL_VERSION);
        int rows = jdbc.update("""
                INSERT INTO lock_version(version, state_digest, content, image_ref, created_at)
                VALUES (?,?,?,?,?)
                """, version.version(), version.stateDigest(), version.content(), version.imageRef(),
                at(version.createdAt()));
        if (rows != 1) {
            throw new IllegalStateException("failed to persist lock_version");
        }
    }

    @Override
    public Optional<LockReadyVersion> findVersion(long version) {
        List<LockReadyVersion> rows = jdbc.query("""
                SELECT version, state_digest, content, image_ref, created_at
                FROM lock_version WHERE version=?
                """, (rs, row) -> ready(rs), version);
        return rows.stream().findFirst();
    }

    @Override
    public Optional<LockReadyVersion> findVersionByDigest(String stateDigest) {
        List<LockReadyVersion> rows = jdbc.query("""
                SELECT version, state_digest, content, image_ref, created_at
                FROM lock_version WHERE state_digest=?
                """, (rs, row) -> ready(rs), stateDigest);
        return rows.stream().findFirst();
    }

    @Override
    public void insertEvent(LockEventType type, String stateDigest, String payloadJson, Instant now) {
        Objects.requireNonNull(type, "type");
        int rows = jdbc.update("""
                INSERT INTO lock_event(event_type, state_digest, payload, created_at)
                VALUES (?, ?, CAST(? AS jsonb), ?)
                """, type.wire(), stateDigest, payloadJson, at(now));
        if (rows != 1) {
            throw new IllegalStateException("failed to persist lock_event");
        }
    }

    @Override
    public List<LockEventRecord> listEventsAfter(long after) {
        return jdbc.query("""
                SELECT id, event_type, state_digest, payload::text, created_at
                FROM lock_event
                WHERE id>?
                ORDER BY id ASC
                LIMIT 1000
                """, (rs, row) -> new LockEventRecord(
                rs.getLong("id"),
                LockEventType.fromWire(rs.getString("event_type")).orElseThrow(),
                rs.getString(COL_STATE_DIGEST),
                rs.getString("payload"),
                instant(rs, COL_CREATED_AT)), after);
    }

    /**
     * @param rs 当前行
     * @return 贡献
     */
    private static LockContribution contribution(ResultSet rs) throws SQLException {
        return new LockContribution(
                LockSourceKind.fromWire(rs.getString("source_kind")).orElseThrow(),
                rs.getString("source_id"),
                rs.getString(COL_VERSION),
                rs.getString("lockfile_text"),
                rs.getString("contribution_digest"),
                instant(rs, COL_CREATED_AT));
    }

    /**
     * @param rs 当前行
     * @return 单行当前状态
     */
    private static LockState state(ResultSet rs) throws SQLException {
        String failure = rs.getString("last_failure_code");
        return new LockState(
                rs.getString(COL_STATE_DIGEST),
                rs.getString("content"),
                LockQueueStatus.fromWire(rs.getString("status")).orElseThrow(),
                rs.getObject("last_ready_version", Long.class),
                rs.getInt("build_attempts"),
                failure == null ? null : LockFailureCode.fromWire(failure).orElseThrow(),
                instant(rs, "updated_at"));
    }

    /**
     * @param rs 当前行
     * @return ready 版本
     */
    private static LockReadyVersion ready(ResultSet rs) throws SQLException {
        return new LockReadyVersion(
                rs.getLong(COL_VERSION),
                rs.getString(COL_STATE_DIGEST),
                rs.getString("content"),
                rs.getString("image_ref"),
                instant(rs, COL_CREATED_AT));
    }

    /**
     * @param rs 当前行
     * @param column timestamptz 列名
     * @return UTC Instant
     */
    private static Instant instant(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, OffsetDateTime.class).toInstant();
    }

    /**
     * @param instant 时刻
     * @return 写入 TIMESTAMPTZ 的偏移时间
     */
    private static OffsetDateTime at(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
