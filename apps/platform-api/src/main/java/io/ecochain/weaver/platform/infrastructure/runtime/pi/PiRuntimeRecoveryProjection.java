package io.ecochain.weaver.platform.infrastructure.runtime.pi;

import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryPort;
import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryProjection;
import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryStatePort;
import io.ecochain.weaver.platform.domain.model.RunStatus;

import java.time.Instant;
import java.util.Objects;

/**
 * Projects Pi recovery observations into the provider-neutral Run lifecycle.
 *
 * <p>Only the injected mutation implementation knows how to persist a Pi
 * execution identity.  This class performs the shared fencing and idempotency
 * checks and never replays, invents, or infers an execution from a provider
 * journal.  An observation with unknown acceptance and no terminal signal is
 * deliberately left unchanged for a later reconciliation pass.</p>
 */
public final class PiRuntimeRecoveryProjection implements RuntimeRecoveryProjection {
    private final RuntimeRecoveryStatePort state;
    private final PiRuntimeRecoveryMutation mutation;

    public PiRuntimeRecoveryProjection(RuntimeRecoveryStatePort state,
                                       PiRuntimeRecoveryMutation mutation) {
        this.state = Objects.requireNonNull(state, "state");
        this.mutation = Objects.requireNonNull(mutation, "mutation");
    }

    @Override
    public void project(RuntimeRecoveryPort.RecoveryResult recovery, Instant observedAt) {
        Objects.requireNonNull(recovery, "recovery");
        Objects.requireNonNull(observedAt, "observedAt");
        RuntimeRecoveryStatePort.RecoveryState run = readAndValidate(recovery);

        if (recovery.observedAt() != null
                && !mutation.recordRecoveryEvidence(recovery, observedAt)) {
            throw new IllegalStateException("pi-recovery-evidence-not-confirmed");
        }

        if (!recovery.executionAccepted()) {
            // The port guarantees this is terminalSignal=NONE.  No local
            // state mutation is safe until the host confirms acceptance.
            return;
        }

        if (recovery.terminalSignal() == RuntimeRecoveryPort.TerminalSignal.AMBIGUOUS) {
            // An accepted execution with an ambiguous observation is still an
            // uncertain boundary.  Bind the opaque execution identity when
            // possible, but never project uncertainty into FAILED: doing so
            // would make a later durable provider observation unable to settle
            // the Run without replaying or inventing a terminal result.
            bindIfNeeded(run, recovery, observedAt);
            return;
        }

        if (recovery.terminalSignal() == RuntimeRecoveryPort.TerminalSignal.NONE) {
            bindIfNeeded(run, recovery, observedAt);
            return;
        }

        if (!isExactTerminal(run, recovery)) {
            if (run.executionId() == null || run.status() == RunStatus.DISPATCHING) {
                boolean bound = mutation.bindRecoveredExecution(
                        recovery.runId(), recovery.runtimeId(), recovery.executionId(), observedAt);
                if (!bound) {
                    run = reread(recovery);
                    if (!isBoundTarget(run, recovery)) {
                        throw new IllegalStateException("pi-recovery-bind-not-confirmed");
                    }
                } else {
                    run = reread(recovery);
                }
            }
            if (!isExactTerminal(run, recovery)) {
                boolean settled = mutation.settleRecoveredExecution(
                        recovery.runId(), recovery.runtimeId(), recovery.executionId(),
                        recovery.terminalSignal(), observedAt, observedAt);
                if (!settled && !isExactTerminal(reread(recovery), recovery)) {
                    throw new IllegalStateException("pi-recovery-settlement-not-confirmed");
                }
            }
        }
    }

    private void bindIfNeeded(RuntimeRecoveryStatePort.RecoveryState run,
                              RuntimeRecoveryPort.RecoveryResult recovery,
                              Instant observedAt) {
        if (run.executionId() != null || run.status() != RunStatus.DISPATCHING) return;
        boolean bound = mutation.bindRecoveredExecution(
                recovery.runId(), recovery.runtimeId(), recovery.executionId(), observedAt);
        if (!bound && !isBoundTarget(reread(recovery), recovery)) {
            throw new IllegalStateException("pi-recovery-bind-not-confirmed");
        }
    }

    private RuntimeRecoveryStatePort.RecoveryState readAndValidate(
            RuntimeRecoveryPort.RecoveryResult recovery) {
        RuntimeRecoveryStatePort.RecoveryState run = state.findRecoveryState(recovery.runId())
                .orElseThrow(() -> new IllegalStateException("pi-recovery-run-missing"));
        if (!run.runtimeId().equals(recovery.runtimeId())) {
            throw new IllegalStateException("pi-recovery-runtime-mismatch");
        }
        if (run.executionId() != null && !run.executionId().equals(recovery.executionId())) {
            throw new IllegalStateException("pi-recovery-execution-mismatch");
        }
        return run;
    }

    private RuntimeRecoveryStatePort.RecoveryState reread(
            RuntimeRecoveryPort.RecoveryResult recovery) {
        return readAndValidate(recovery);
    }

    private boolean isBoundTarget(RuntimeRecoveryStatePort.RecoveryState run,
                                  RuntimeRecoveryPort.RecoveryResult recovery) {
        return run.executionId() != null
                && run.executionId().equals(recovery.executionId())
                && (run.status() == RunStatus.RUNNING || isExactTerminal(run, recovery));
    }

    private boolean isExactTerminal(RuntimeRecoveryStatePort.RecoveryState run,
                                    RuntimeRecoveryPort.RecoveryResult recovery) {
        if (run.executionId() == null || !run.executionId().equals(recovery.executionId())
                || !run.status().isTerminal()) return false;
        return switch (recovery.terminalSignal()) {
            case COMPLETED -> run.status() == RunStatus.SUCCEEDED;
            case FAILED -> run.status() == RunStatus.FAILED;
            case AMBIGUOUS -> false;
            case ABORTED -> run.status() == RunStatus.FAILED || run.status() == RunStatus.CANCELLED;
            case NONE -> false;
        };
    }
}
