package io.ecochain.weaver.platform.application.runtime;

import java.time.Instant;
import java.util.UUID;
import java.util.Optional;

/** Durable Runtime placement gate. Cancellation deliberately does not use this port. */
public interface RuntimeAdmissionGate {
    enum State { OPEN, DRAINING, BLOCKED }

    State state(UUID runtimeId);

    /**
     * Durable dispatch authority.  The generation is part of the authority,
     * not merely an observation: a RELEASED capability can be reacquired under
     * the same run fence, so a stale holder must never settle the newer UNKNOWN
     * generation.
     */
    record Capability(UUID runtimeId, UUID runId, long runFencingToken, long admissionFencingToken,
                      long dispatchGeneration) {
        public Capability(UUID runtimeId, UUID runId, long runFencingToken, long admissionFencingToken) {
            this(runtimeId, runId, runFencingToken, admissionFencingToken, 1);
        }

        public Capability {
            if (dispatchGeneration < 1) throw new IllegalArgumentException("invalid-dispatch-generation");
        }
    }

    record Acquisition(Capability capability, boolean dispatchPermitted) {}

    enum Settlement { ACCEPTED, REJECTED_BEFORE_SIDE_EFFECT, RETRY_BEFORE_SIDE_EFFECT }

    /** Durable acquire; implementations must fail closed when admission is not OPEN. */
    default Optional<Acquisition> acquire(UUID runtimeId, UUID runId, long runFencingToken) {
        return Optional.empty();
    }

    default Optional<Acquisition> acquireClaimed(UUID runtimeId, UUID runId, long fence, String owner, Instant now) {
        return acquire(runtimeId, runId, fence);
    }

    /** Settles only outcomes proven not to require recovery. Unknown outcomes remain durable. */
    default void settle(Capability capability, Settlement settlement) {
        throw new UnsupportedOperationException("durable runtime admission settlement is required");
    }

    /** Atomically fail the fenced Run and release its capability only with complete non-acceptance proof. */
    default boolean rejectBeforeAcceptance(Capability capability, String owner, long expectedVersion, Instant now) {
        return false;
    }

    default boolean isOpen(UUID runtimeId) {
        return state(runtimeId) == State.OPEN;
    }
}
