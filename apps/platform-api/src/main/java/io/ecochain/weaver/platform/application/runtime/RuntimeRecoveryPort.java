package io.ecochain.weaver.platform.application.runtime;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.time.Instant;

/**
 * Provider-neutral access to durable executions that require recovery.
 *
 * <p>Recovery must not launch a new execution or replay an uncertain model call. A provider may
 * reconcile already-durable intent, including a previously requested cancellation, and report
 * only the bounded facts required by the control plane.</p>
 */
public interface RuntimeRecoveryPort {
    List<UUID> recoveryCandidates(int limit);

    RecoveryResult recover(UUID runId);

    enum TerminalSignal { NONE, COMPLETED, ABORTED, FAILED, AMBIGUOUS }

    /** Provider identities remain opaque outside their adapter. */
    record RecoveryResult(UUID runId, UUID runtimeId, String executionId,
                          boolean executionAccepted, TerminalSignal terminalSignal,
                          Instant observedAt, String evidenceDigest, String uncertaintyReason,
                          long observedCursor, long stateVersion) {
        private static final int MAX_EXECUTION_ID_LENGTH = 255;

        public RecoveryResult(UUID runId, UUID runtimeId, String executionId,
                              boolean executionAccepted, TerminalSignal terminalSignal) {
            this(runId, runtimeId, executionId, executionAccepted, terminalSignal, null, null, null, -1, 0);
        }

        public RecoveryResult {
            Objects.requireNonNull(runId, "runId");
            Objects.requireNonNull(runtimeId, "runtimeId");
            Objects.requireNonNull(terminalSignal, "terminalSignal");
            if (executionId == null || executionId.isBlank()
                    || executionId.length() > MAX_EXECUTION_ID_LENGTH
                    || executionId.codePoints().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("execution identity is not a bounded printable value");
            }
            if (!executionAccepted && terminalSignal != TerminalSignal.NONE) {
                throw new IllegalArgumentException("terminal recovery requires accepted execution evidence");
            }
            if (observedAt != null && evidenceDigest == null)
                throw new IllegalArgumentException("observed recovery evidence requires digest");
            if (evidenceDigest != null && !evidenceDigest.matches("sha256:[a-f0-9]{64}"))
                throw new IllegalArgumentException("invalid recovery evidence digest");
            if (observedCursor < -1) throw new IllegalArgumentException("invalid recovery observed cursor");
            if (stateVersion < 0) throw new IllegalArgumentException("invalid recovery state version");
        }

        public RecoveryResult(UUID runId, UUID runtimeId, String executionId,
                              boolean executionAccepted, TerminalSignal terminalSignal,
                              Instant observedAt, String evidenceDigest, String uncertaintyReason,
                              long observedCursor) {
            this(runId, runtimeId, executionId, executionAccepted, terminalSignal,
                    observedAt, evidenceDigest, uncertaintyReason, observedCursor, 0);
        }
    }
}
