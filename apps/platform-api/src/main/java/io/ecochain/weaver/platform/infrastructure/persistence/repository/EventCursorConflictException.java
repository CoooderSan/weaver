package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import java.util.UUID;

public final class EventCursorConflictException extends IllegalStateException {
    public EventCursorConflictException(UUID runId, long cursor) {
        super("event cursor " + cursor + " for run " + runId + " already contains different content");
    }
}
