package io.ecochain.weaver.platform.application.runtime;

import java.time.Duration;

/**
 * Provider-neutral execution strategy used by the control plane boundary.
 *
 * <p>The strategy deliberately exposes only a provider-neutral request, opaque
 * execution identity and coordination outcomes. Provider SDK types, journals,
 * persistence DTOs and wire contracts stay behind an adapter.</p>
 */
public interface RuntimeExecutionStrategy {
    DispatchOutcome dispatch(RuntimeExecutionRequest request, Duration timeout);

    CancelOutcome cancel(RuntimeCancellationRequest request, Duration timeout);

    enum DispatchStatus {
        ACCEPTED,
        REJECTED_BEFORE_ACCEPTANCE,
        RETRY_BEFORE_SIDE_EFFECT,
        RECOVERY_OWNED
    }

    record DispatchOutcome(DispatchStatus status, String executionId) {
        private static final int MAX_EXECUTION_ID_LENGTH = 255;

        public DispatchOutcome {
            if (status == null) {
                throw new IllegalArgumentException("dispatch status is required");
            }
            boolean hasIdentity = executionId != null && !executionId.isBlank();
            if ((status == DispatchStatus.ACCEPTED || status == DispatchStatus.RECOVERY_OWNED) && !hasIdentity) {
                throw new IllegalArgumentException("accepted or recovery-owned execution must have an identity");
            }
            if ((status == DispatchStatus.REJECTED_BEFORE_ACCEPTANCE
                    || status == DispatchStatus.RETRY_BEFORE_SIDE_EFFECT) && hasIdentity) {
                throw new IllegalArgumentException("pre-acceptance outcome must not have an execution identity");
            }
            if (hasIdentity && (executionId.length() > MAX_EXECUTION_ID_LENGTH
                    || executionId.codePoints().anyMatch(Character::isISOControl))) {
                throw new IllegalArgumentException("execution identity is not a bounded printable value");
            }
        }
    }

    enum CancelStatus {
        DELIVERED,
        RETRY_BEFORE_SIDE_EFFECT,
        RECOVERY_OWNED,
        CANCELLED_BEFORE_EXECUTION
    }

    record CancelOutcome(CancelStatus status) {
        public CancelOutcome {
            if (status == null) throw new IllegalArgumentException("cancel status is required");
        }
    }
}
