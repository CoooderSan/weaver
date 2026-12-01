package io.ecochain.weaver.platform.application.runtime;

import io.ecochain.weaver.platform.domain.model.RunStatus;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Durable, provider-neutral facts needed to reconcile a recovered execution. */
public interface RuntimeRecoveryStatePort {
    Optional<RecoveryState> findRecoveryState(UUID runId);

    /** Bounded immutable state; deliberately excludes the full Run and provider journals. */
    record RecoveryState(UUID runId, UUID runtimeId, String executionId, RunStatus status) {
        private static final int MAX_EXECUTION_ID_LENGTH = 255;

        public RecoveryState {
            Objects.requireNonNull(runId, "runId");
            Objects.requireNonNull(runtimeId, "runtimeId");
            Objects.requireNonNull(status, "status");
            if (executionId != null && (executionId.isBlank()
                    || executionId.length() > MAX_EXECUTION_ID_LENGTH
                    || executionId.codePoints().anyMatch(Character::isISOControl))) {
                throw new IllegalArgumentException("execution identity is not a bounded printable value");
            }
        }
    }
}
