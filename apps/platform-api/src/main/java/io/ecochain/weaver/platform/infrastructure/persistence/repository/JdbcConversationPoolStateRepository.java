package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import io.ecochain.weaver.platform.domain.model.ConversationReclaimState;
import io.ecochain.weaver.platform.domain.repository.ConversationPoolStateRepository;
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
 * 会话池旁表 JDBC 实现
 */
@Repository
public class JdbcConversationPoolStateRepository implements ConversationPoolStateRepository {
    private static final String CONVERSATION_ID = "conversationId";
    private static final String RUNTIME_ID = "runtimeId";

    private final JdbcTemplate jdbc;

    /**
     * @param jdbc JDBC；不可空
     */
    public JdbcConversationPoolStateRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Snapshot getOrDefault(UUID conversationId) {
        return find(conversationId).orElseGet(() ->
                new Snapshot(conversationId, ConversationReclaimState.HOT, null, null, null, null, Instant.EPOCH));
    }

    @Override
    public Optional<Snapshot> find(UUID conversationId) {
        Objects.requireNonNull(conversationId, CONVERSATION_ID);
        return jdbc.query("SELECT * FROM conversation_pool_state WHERE conversation_id=?",
                this::map, conversationId).stream().findFirst();
    }

    @Override
    public void setReclaimState(UUID conversationId, ConversationReclaimState state, Instant now) {
        Objects.requireNonNull(conversationId, CONVERSATION_ID);
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(now, "now");
        jdbc.update("""
                INSERT INTO conversation_pool_state(conversation_id, reclaim_state, updated_at)
                VALUES (?,?,?)
                ON CONFLICT (conversation_id) DO UPDATE
                  SET reclaim_state = EXCLUDED.reclaim_state,
                      updated_at = EXCLUDED.updated_at
                """, conversationId, state.toStorage(), at(now));
    }

    @Override
    public void setIdleTtlSeconds(UUID conversationId, int idleTtlSeconds, Instant now) {
        Objects.requireNonNull(conversationId, CONVERSATION_ID);
        Objects.requireNonNull(now, "now");
        if (idleTtlSeconds < 60 || idleTtlSeconds > 604_800) {
            throw new IllegalArgumentException("idleTtlSeconds must be between 60 and 604800");
        }
        jdbc.update("""
                INSERT INTO conversation_pool_state(conversation_id, reclaim_state, idle_ttl_seconds, updated_at)
                VALUES (?, 'hot', ?, ?)
                ON CONFLICT (conversation_id) DO UPDATE
                  SET idle_ttl_seconds = EXCLUDED.idle_ttl_seconds,
                      updated_at = EXCLUDED.updated_at
                """, conversationId, idleTtlSeconds, at(now));
    }

    @Override
    public void pinSticky(UUID conversationId, String replicaId, String endpoint, Instant now) {
        Objects.requireNonNull(conversationId, CONVERSATION_ID);
        Objects.requireNonNull(now, "now");
        jdbc.update("""
                INSERT INTO conversation_pool_state(
                    conversation_id, reclaim_state, sticky_replica_id, sticky_endpoint, sticky_updated_at, updated_at)
                VALUES (?, 'hot', ?, ?, ?, ?)
                ON CONFLICT (conversation_id) DO UPDATE
                  SET sticky_replica_id = EXCLUDED.sticky_replica_id,
                      sticky_endpoint = EXCLUDED.sticky_endpoint,
                      sticky_updated_at = EXCLUDED.sticky_updated_at,
                      updated_at = EXCLUDED.updated_at
                """, conversationId, replicaId, endpoint, at(now), at(now));
    }

    @Override
    public void clearSticky(UUID conversationId, Instant now) {
        Objects.requireNonNull(conversationId, CONVERSATION_ID);
        Objects.requireNonNull(now, "now");
        jdbc.update("""
                INSERT INTO conversation_pool_state(conversation_id, reclaim_state, updated_at)
                VALUES (?, 'hot', ?)
                ON CONFLICT (conversation_id) DO UPDATE
                  SET sticky_replica_id = NULL,
                      sticky_endpoint = NULL,
                      sticky_updated_at = NULL,
                      updated_at = EXCLUDED.updated_at
                """, conversationId, at(now));
    }

    @Override
    public int clearStickyForRuntime(UUID runtimeId, Instant now) {
        Objects.requireNonNull(runtimeId, RUNTIME_ID);
        Objects.requireNonNull(now, "now");
        // 冷池 Pod IP 失效：清掉该 runtime 下全部开放会话 sticky，避免冷续首 turn 打旧 endpoint
        return jdbc.update("""
                UPDATE conversation_pool_state s
                   SET sticky_replica_id = NULL,
                       sticky_endpoint = NULL,
                       sticky_updated_at = NULL,
                       updated_at = ?
                  FROM conversation c
                 WHERE s.conversation_id = c.id
                   AND c.runtime_id = ?
                   AND c.status <> 'CLOSED'
                """, at(now), runtimeId);
    }

    @Override
    public List<UUID> listIdleHotConversations(UUID runtimeId, Instant idleBefore, int limit) {
        Objects.requireNonNull(runtimeId, RUNTIME_ID);
        Objects.requireNonNull(idleBefore, "idleBefore");
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be positive");
        }
        // 无旁表行视为 hot；CLOSED 不参与回收扫描
        return jdbc.query("""
                SELECT c.id
                  FROM conversation c
                  LEFT JOIN conversation_pool_state s ON s.conversation_id = c.id
                 WHERE c.runtime_id = ?
                   AND c.status <> 'CLOSED'
                   AND c.last_active_at < ?
                   AND COALESCE(s.reclaim_state, 'hot') = 'hot'
                 ORDER BY c.last_active_at ASC
                 LIMIT ?
                """, (rs, row) -> rs.getObject(1, UUID.class), runtimeId, at(idleBefore), limit);
    }

    @Override
    public boolean hasActiveSince(UUID runtimeId, Instant since) {
        Objects.requireNonNull(runtimeId, RUNTIME_ID);
        Objects.requireNonNull(since, "since");
        Boolean active = jdbc.queryForObject("""
                SELECT EXISTS(
                    SELECT 1 FROM conversation
                     WHERE runtime_id=? AND status <> 'CLOSED' AND last_active_at >= ?)
                """, Boolean.class, runtimeId, at(since));
        return Boolean.TRUE.equals(active);
    }

    @Override
    public boolean hasConversationInsideIdleWindow(UUID runtimeId, int workloadIdleTtlSeconds, Instant now) {
        Objects.requireNonNull(runtimeId, RUNTIME_ID);
        Objects.requireNonNull(now, "now");
        if (workloadIdleTtlSeconds < 60 || workloadIdleTtlSeconds > 604_800) {
            throw new IllegalArgumentException("workloadIdleTtlSeconds must be between 60 and 604800");
        }
        // 生效 TTL = COALESCE(会话 invoke 覆盖, workload 缺省)；窗口内仍活跃则禁 drain
        Boolean active = jdbc.queryForObject("""
                SELECT EXISTS(
                    SELECT 1
                      FROM conversation c
                      LEFT JOIN conversation_pool_state s ON s.conversation_id = c.id
                     WHERE c.runtime_id = ?
                       AND c.status <> 'CLOSED'
                       AND c.last_active_at >= (?::timestamptz
                           - make_interval(secs => COALESCE(s.idle_ttl_seconds, ?))))
                """, Boolean.class, runtimeId, at(now), workloadIdleTtlSeconds);
        return Boolean.TRUE.equals(active);
    }

    @Override
    public int markRuntimeConversations(UUID runtimeId, ConversationReclaimState state, Instant now) {
        Objects.requireNonNull(runtimeId, RUNTIME_ID);
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(now, "now");
        // 为该 runtime 下仍开放的会话补齐旁表并统一态
        return jdbc.update("""
                INSERT INTO conversation_pool_state(conversation_id, reclaim_state, updated_at)
                SELECT c.id, ?, ?
                  FROM conversation c
                 WHERE c.runtime_id = ? AND c.status <> 'CLOSED'
                ON CONFLICT (conversation_id) DO UPDATE
                  SET reclaim_state = EXCLUDED.reclaim_state,
                      updated_at = EXCLUDED.updated_at
                """, state.toStorage(), at(now), runtimeId);
    }

    private Snapshot map(ResultSet rs, int row) throws SQLException {
        Instant stickyAt = rs.getObject("sticky_updated_at", OffsetDateTime.class) == null
                ? null
                : rs.getObject("sticky_updated_at", OffsetDateTime.class).toInstant();
        int idleTtl = rs.getInt("idle_ttl_seconds");
        Integer idleOverride = rs.wasNull() ? null : idleTtl;
        return new Snapshot(
                rs.getObject("conversation_id", UUID.class),
                ConversationReclaimState.fromStorage(rs.getString("reclaim_state")),
                rs.getString("sticky_replica_id"),
                rs.getString("sticky_endpoint"),
                stickyAt,
                idleOverride,
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private static OffsetDateTime at(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
