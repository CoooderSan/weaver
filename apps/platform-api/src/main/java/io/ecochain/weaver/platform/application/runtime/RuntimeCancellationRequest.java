package io.ecochain.weaver.platform.application.runtime;

import java.time.Instant;
import java.util.Objects;

/** Provider-neutral cancellation command for one runtime execution. */
public record RuntimeCancellationRequest(
        RuntimeExecutionRequest execution,
        Instant requestedAt,
        String reason) {

    public RuntimeCancellationRequest {
        Objects.requireNonNull(execution, "execution");
        Objects.requireNonNull(requestedAt, "requestedAt");
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("reason is required");
        }
        if (reason.codePointCount(0, reason.length()) > 500
                || reason.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("reason is not a bounded printable value");
        }
    }
}
