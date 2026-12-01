package io.ecochain.weaver.platform.domain.model;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** One submission inside a conversation, backed by exactly one Run. */
public record ConversationTurn(
        UUID id,
        UUID conversationId,
        long seq,
        UUID runId,
        String requestId,
        ConversationTurnState state,
        Instant createdAt) {

    public ConversationTurn {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(conversationId, "conversationId");
        if (seq < 1) throw new IllegalArgumentException("seq must be positive");
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(requestId, "requestId");
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(createdAt, "createdAt");
    }
}
