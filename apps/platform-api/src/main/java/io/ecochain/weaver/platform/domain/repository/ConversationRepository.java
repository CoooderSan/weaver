package io.ecochain.weaver.platform.domain.repository;

import io.ecochain.weaver.platform.domain.model.Conversation;
import io.ecochain.weaver.platform.domain.model.ConversationStatus;
import io.ecochain.weaver.platform.domain.model.ConversationTurn;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Provider-neutral persistence port for platform-managed conversations.
 *
 * <p>Turn submission relies on two invariants that the implementation must
 * preserve: the conversation row is locked for the duration of a submission,
 * and a conversation never has more than one non-terminal Run.</p>
 */
public interface ConversationRepository {

    /** Result of an idempotent create. {@code created} is false for a replay. */
    record CreateResult(Conversation conversation, String requestHash, boolean created) {
    }

    /** Everything needed to create a conversation idempotently. */
    record NewConversation(UUID id, UUID deploymentId, UUID deploymentRevisionId, UUID agentVersionId,
                           UUID runtimeId, String principal, String idempotencyKey, String requestHash,
                           java.time.Instant now) {
    }

    /** Turn plus the request hash recorded when it was admitted. */
    record TurnLookup(ConversationTurn turn, String requestHash) {
    }

    /** One event of one turn, ordered by (turnSeq, cursor) within a conversation. */
    record ConversationEvent(long turnSeq, UUID runId, long cursor, String type,
                             java.time.Instant occurredAt, String payloadJson) {
    }

    CreateResult createIfAbsent(NewConversation request);

    Optional<Conversation> findById(UUID id);

    /** {@code SELECT ... FOR UPDATE}; serializes submissions for one conversation. */
    Optional<Conversation> lockById(UUID id);

    Optional<TurnLookup> findTurnByRequest(UUID conversationId, String requestId);

    boolean hasActiveTurn(UUID conversationId);

    long nextTurnSeq(UUID conversationId);

    ConversationTurn insertTurn(UUID id,
                                UUID conversationId,
                                long seq,
                                UUID runId,
                                String requestId,
                                String requestHash,
                                Instant now);

    List<ConversationTurn> listTurns(UUID conversationId);

    /** Events across every turn of the conversation after the given position. */
    List<ConversationEvent> listEvents(UUID conversationId, long afterSeq, long afterCursor, int limit);

    /** Records the conversation lineage on the Run row. */
    void bindRunConversation(UUID runId, UUID conversationId, long seq);

    /**
     * 查找 Run 所属会话，供事件扇出；未绑定则 empty
     *
     * @param runId Run 主键；不可空
     * @return 绑定的 conversationId
     */
    Optional<UUID> findConversationIdByRunId(UUID runId);

    void touch(UUID id, ConversationStatus status, Instant now);
}
