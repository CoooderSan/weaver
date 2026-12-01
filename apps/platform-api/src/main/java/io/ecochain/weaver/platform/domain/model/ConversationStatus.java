package io.ecochain.weaver.platform.domain.model;

/** Lifecycle of a platform-managed conversation. */
public enum ConversationStatus {
    ACTIVE,
    IDLE,
    CLOSED;

    /** A closed conversation accepts no further turns. Idle conversations do. */
    public boolean acceptsNewTurns() {
        return this != CLOSED;
    }
}
