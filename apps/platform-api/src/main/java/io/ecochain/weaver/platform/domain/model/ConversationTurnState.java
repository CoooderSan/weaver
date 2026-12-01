package io.ecochain.weaver.platform.domain.model;

/**
 * Effective state of one conversation turn.
 *
 * <p>The authoritative source is the Run bound to the turn; this projection
 * never becomes a second state machine.</p>
 */
public enum ConversationTurnState {
    QUEUED,
    RUNNING,
    DONE,
    FAILED,
    CANCELLED;

    public boolean isTerminal() {
        return this == DONE || this == FAILED || this == CANCELLED;
    }

    public static ConversationTurnState fromRunStatus(RunStatus status) {
        return switch (status) {
            case QUEUED, DISPATCHING -> QUEUED;
            case RUNNING -> RUNNING;
            case SUCCEEDED -> DONE;
            case FAILED -> FAILED;
            case CANCELLED -> CANCELLED;
        };
    }
}
