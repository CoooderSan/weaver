package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import io.ecochain.weaver.platform.domain.model.Conversation;
import io.ecochain.weaver.platform.domain.model.ConversationStatus;
import io.ecochain.weaver.platform.domain.model.ConversationTurn;
import io.ecochain.weaver.platform.domain.model.ConversationTurnState;
import io.ecochain.weaver.platform.domain.model.RunStatus;
import io.ecochain.weaver.platform.domain.repository.ConversationRepository;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class JdbcConversationRepository implements ConversationRepository {
    private static final String FIELD_STATUS = "status";

    private final JdbcTemplate jdbc;

    public JdbcConversationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public CreateResult createIfAbsent(NewConversation request) {
        int inserted = jdbc.update("""
                INSERT INTO conversation(id,deployment_id,deployment_revision_id,agent_version_id,runtime_id,
                                         created_by,create_key,create_hash,status,created_at,last_active_at)
                VALUES (?,?,?,?,?,?,?,?, 'ACTIVE', ?, ?)
                ON CONFLICT (created_by,create_key) DO NOTHING
                """, request.id(), request.deploymentId(), request.deploymentRevisionId(), request.agentVersionId(),
                request.runtimeId(), request.principal(), request.idempotencyKey(), request.requestHash(),
                at(request.now()), at(request.now()));
        StoredConversation stored = jdbc.query("""
                SELECT c.* FROM conversation c WHERE c.created_by=? AND c.create_key=?
                """, (rs, row) -> new StoredConversation(mapConversation(rs, row), rs.getString("create_hash")),
                request.principal(), request.idempotencyKey()).stream().findFirst()
                .orElseThrow(() -> new IllegalStateException("conversation create replay is missing"));
        return new CreateResult(stored.conversation(), stored.createHash(),
                inserted == 1 && stored.conversation().id().equals(request.id()));
    }
    @Override
    public Optional<Conversation> findById(UUID id) {
        return jdbc.query("SELECT * FROM conversation WHERE id=?", this::mapConversation, id)
                .stream().findFirst();
    }

    @Override
    public Optional<Conversation> lockById(UUID id) {
        return jdbc.query("SELECT * FROM conversation WHERE id=? FOR UPDATE", this::mapConversation, id)
                .stream().findFirst();
    }

    @Override
    public Optional<TurnLookup> findTurnByRequest(UUID conversationId, String requestId) {
        return jdbc.query("""
                SELECT t.id,t.conversation_id,t.seq,t.run_id,t.request_id,t.request_hash,t.created_at,r.status
                FROM conversation_turn t JOIN platform_run r ON r.id=t.run_id
                WHERE t.conversation_id=? AND t.request_id=?
                """, (rs, row) -> new TurnLookup(mapTurn(rs, rs.getString(FIELD_STATUS)), rs.getString("request_hash")),
                conversationId, requestId).stream().findFirst();
    }

    @Override
    public boolean hasActiveTurn(UUID conversationId) {
        Boolean active = jdbc.queryForObject("""
                SELECT EXISTS(
                    SELECT 1 FROM conversation_turn t JOIN platform_run r ON r.id=t.run_id
                    WHERE t.conversation_id=? AND r.status IN ('QUEUED','DISPATCHING','RUNNING'))
                """, Boolean.class, conversationId);
        return Boolean.TRUE.equals(active);
    }

    @Override
    public long nextTurnSeq(UUID conversationId) {
        Long next = jdbc.queryForObject(
                "SELECT COALESCE(MAX(seq),0)+1 FROM conversation_turn WHERE conversation_id=?",
                Long.class, conversationId);
        return next == null ? 1L : next;
    }

    @Override
    public ConversationTurn insertTurn(UUID id,
                                       UUID conversationId,
                                       long seq,
                                       UUID runId,
                                       String requestId,
                                       String requestHash,
                                       Instant now) {
        try {
            jdbc.update("""
                    INSERT INTO conversation_turn(id,conversation_id,seq,run_id,request_id,request_hash,created_at)
                    VALUES (?,?,?,?,?,?,?)
                    """, id, conversationId, seq, runId, requestId, requestHash, at(now));
        } catch (DuplicateKeyException duplicate) {
            return findTurnByRequest(conversationId, requestId)
                    .map(TurnLookup::turn)
                    .orElseThrow(() -> duplicate);
        }
        return new ConversationTurn(id, conversationId, seq, runId, requestId,
                ConversationTurnState.QUEUED, now);
    }

    @Override
    public List<ConversationTurn> listTurns(UUID conversationId) {
        return jdbc.query("""
                SELECT t.id,t.conversation_id,t.seq,t.run_id,t.request_id,t.created_at,r.status
                FROM conversation_turn t JOIN platform_run r ON r.id=t.run_id
                WHERE t.conversation_id=? ORDER BY t.seq ASC
                """, (rs, row) -> mapTurn(rs, rs.getString(FIELD_STATUS)), conversationId);
    }

    @Override
    public List<ConversationEvent> listEvents(UUID conversationId, long afterSeq, long afterCursor, int limit) {
        return jdbc.query("""
                SELECT t.seq AS turn_seq, e.run_id, e.cursor, e.event_type, e.occurred_at,
                       e.payload::text AS payload
                FROM run_event e JOIN conversation_turn t ON t.run_id=e.run_id
                WHERE t.conversation_id=?
                  AND (t.seq > ? OR (t.seq = ? AND e.cursor > ?))
                ORDER BY t.seq ASC, e.cursor ASC
                LIMIT ?
                """, (rs, row) -> new ConversationEvent(
                        rs.getLong("turn_seq"),
                        rs.getObject("run_id", UUID.class),
                        rs.getLong("cursor"),
                        rs.getString("event_type"),
                        instant(rs, "occurred_at"),
                        rs.getString("payload")),
                conversationId, afterSeq, afterSeq, afterCursor, limit);
    }

    @Override
    public void bindRunConversation(UUID runId, UUID conversationId, long seq) {
        jdbc.update("UPDATE platform_run SET conversation_id=?, turn_seq=? WHERE id=? AND conversation_id IS NULL",
                conversationId, seq, runId);
    }

    @Override
    public Optional<UUID> findConversationIdByRunId(UUID runId) {
        List<UUID> ids = jdbc.query(
                "SELECT conversation_id FROM platform_run WHERE id=? AND conversation_id IS NOT NULL",
                (rs, row) -> rs.getObject("conversation_id", UUID.class), runId);
        return ids.stream().findFirst();
    }

    @Override
    public void touch(UUID id, ConversationStatus status, Instant now) {
        jdbc.update("UPDATE conversation SET status=?, last_active_at=? WHERE id=?",
                status.name(), at(now), id);
    }

    private record StoredConversation(Conversation conversation, String createHash) {
    }

    private Conversation mapConversation(ResultSet rs, int row) throws SQLException {
        return new Conversation(
                rs.getObject("id", UUID.class),
                rs.getObject("deployment_id", UUID.class),
                rs.getObject("deployment_revision_id", UUID.class),
                rs.getObject("agent_version_id", UUID.class),
                rs.getObject("runtime_id", UUID.class),
                ConversationStatus.valueOf(rs.getString(FIELD_STATUS)),
                instant(rs, "created_at"),
                instant(rs, "last_active_at"));
    }

    private ConversationTurn mapTurn(ResultSet rs, String runStatus) throws SQLException {
        return new ConversationTurn(
                rs.getObject("id", UUID.class),
                rs.getObject("conversation_id", UUID.class),
                rs.getLong("seq"),
                rs.getObject("run_id", UUID.class),
                rs.getString("request_id"),
                ConversationTurnState.fromRunStatus(RunStatus.valueOf(runStatus)),
                instant(rs, "created_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static OffsetDateTime at(Instant instant) {
        return OffsetDateTime.ofInstant(instant.truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC);
    }
}
