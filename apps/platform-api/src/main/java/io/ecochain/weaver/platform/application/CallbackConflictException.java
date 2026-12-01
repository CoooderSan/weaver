package io.ecochain.weaver.platform.application;

import java.util.UUID;

public final class CallbackConflictException extends RuntimeException {
    private final UUID runId;
    public CallbackConflictException(UUID runId, String message) { super(message); this.runId = runId; }
    public UUID runId() { return runId; }
}
