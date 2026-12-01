package io.ecochain.weaver.platform.domain.model;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Platform-managed multi-turn conversation.
 *
 * <p>The deployment revision is frozen at creation; later revision changes do
 * not affect an existing conversation.</p>
 */
public record Conversation(
        UUID id,
        UUID deploymentId,
        UUID deploymentRevisionId,
        UUID agentVersionId,
        UUID runtimeId,
        ConversationStatus status,
        Instant createdAt,
        Instant lastActiveAt) {

    public Conversation {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(deploymentId, "deploymentId");
        Objects.requireNonNull(deploymentRevisionId, "deploymentRevisionId");
        Objects.requireNonNull(agentVersionId, "agentVersionId");
        Objects.requireNonNull(runtimeId, "runtimeId");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(lastActiveAt, "lastActiveAt");
    }
}
