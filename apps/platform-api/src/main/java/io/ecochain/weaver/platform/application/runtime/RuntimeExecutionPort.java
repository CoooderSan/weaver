package io.ecochain.weaver.platform.application.runtime;

import java.util.UUID;

/**
 * Provider-neutral port for runtimes that own a durable execution journal.
 *
 * <p>The control plane only depends on this contract. A provider adapter may
 * implement the journal/recovery semantics without exposing its SDK or wire
 * types to dispatch orchestration.</p>
 */
public interface RuntimeExecutionPort {
    boolean claimsRuntime(UUID runtimeId);

    DispatchResult dispatch(RuntimeExecutionRequest request);

    enum DispatchDisposition {
        ACCEPTED,
        /** This attempt was definitively refused. Earlier attempts still require fencing. */
        REJECTED_BEFORE_ACCEPTANCE,
        RETRY_BEFORE_SIDE_EFFECT,
        RECOVERY_OWNED
    }

    CancelResult cancel(RuntimeCancellationRequest request);

    /**
     * Closed, provider-neutral cancellation outcomes exposed to the control
     * plane.  Provider adapters must translate their native protocol into one
     * of these dispositions before returning from {@link #cancel}.
     */
    enum CancelDisposition {
        RETRY_BEFORE_SIDE_EFFECT,
        CANCELLED_BEFORE_EXECUTION,
        RECOVERY_OWNED,
        DELIVERED
    }

    class DispatchResult {
        private static final int MAX_EXECUTION_ID_LENGTH = 255;

        private final String executionId;
        private final DispatchDisposition disposition;

        public DispatchResult(String executionId, DispatchDisposition disposition) {
            if (disposition == null) {
                throw new IllegalArgumentException("dispatch disposition is required");
            }
            if (executionId != null && (executionId.isBlank()
                    || executionId.length() > MAX_EXECUTION_ID_LENGTH
                    || executionId.codePoints().anyMatch(Character::isISOControl))) {
                throw new IllegalArgumentException("execution identity is not a bounded printable value");
            }
            boolean hasIdentity = executionId != null;
            if ((disposition == DispatchDisposition.ACCEPTED
                    || disposition == DispatchDisposition.RECOVERY_OWNED) && !hasIdentity) {
                throw new IllegalArgumentException("accepted or recovery-owned dispatch requires an execution identity");
            }
            if ((disposition == DispatchDisposition.RETRY_BEFORE_SIDE_EFFECT
                    || disposition == DispatchDisposition.REJECTED_BEFORE_ACCEPTANCE) && hasIdentity) {
                throw new IllegalArgumentException("unaccepted dispatch must not carry an execution identity");
            }
            this.executionId = executionId;
            this.disposition = disposition;
        }

        public final String executionId() { return executionId; }
        public final DispatchDisposition disposition() { return disposition; }
    }

    record CancelResult(CancelDisposition disposition) {
        public CancelResult {
            if (disposition == null) {
                throw new IllegalArgumentException("cancellation disposition is required");
            }
        }
    }
}
