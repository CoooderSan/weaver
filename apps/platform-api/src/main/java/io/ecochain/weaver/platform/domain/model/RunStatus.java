package io.ecochain.weaver.platform.domain.model;

import java.util.EnumSet;
import java.util.Set;

public enum RunStatus {
    QUEUED,
    DISPATCHING,
    RUNNING,
    SUCCEEDED,
    FAILED,
    CANCELLED;

    public boolean isTerminal() {
        return this == SUCCEEDED || this == FAILED || this == CANCELLED;
    }

    public boolean canTransitionTo(RunStatus target) {
        if (target == this) {
            return true;
        }
        return switch (this) {
            case QUEUED -> EnumSet.of(DISPATCHING, CANCELLED).contains(target);
            case DISPATCHING -> EnumSet.of(RUNNING, FAILED, CANCELLED).contains(target);
            case RUNNING -> EnumSet.of(SUCCEEDED, FAILED, CANCELLED).contains(target);
            case SUCCEEDED, FAILED, CANCELLED -> false;
        };
    }

    public static Set<RunStatus> terminalStatuses() {
        return Set.of(SUCCEEDED, FAILED, CANCELLED);
    }
}
