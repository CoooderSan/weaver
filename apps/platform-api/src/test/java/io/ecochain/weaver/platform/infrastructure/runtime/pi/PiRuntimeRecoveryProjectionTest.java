package io.ecochain.weaver.platform.infrastructure.runtime.pi;

import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryPort;
import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryStatePort;
import io.ecochain.weaver.platform.domain.model.RunStatus;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class PiRuntimeRecoveryProjectionTest {
    private static final Instant NOW = Instant.parse("2026-09-29T00:00:00Z");
    private final UUID runtimeId = UUID.randomUUID();
    private final RuntimeRecoveryStatePort state = mock(RuntimeRecoveryStatePort.class);
    private final PiRuntimeRecoveryMutation mutation = mock(PiRuntimeRecoveryMutation.class);
    private final PiRuntimeRecoveryProjection projection = new PiRuntimeRecoveryProjection(state, mutation);

    @Test
    void bindsAcceptedDispatchingExecutionThroughPiMutationOnly() {
        UUID runId = UUID.randomUUID();
        UUID executionId = UUID.randomUUID();
        when(state.findRecoveryState(runId)).thenReturn(Optional.of(
                new RuntimeRecoveryStatePort.RecoveryState(runId, runtimeId, null, RunStatus.DISPATCHING)),
                Optional.of(new RuntimeRecoveryStatePort.RecoveryState(
                        runId, runtimeId, executionId.toString(), RunStatus.RUNNING)));
        when(mutation.bindRecoveredExecution(runId, runtimeId, executionId.toString(), NOW)).thenReturn(true);

        projection.project(recovery(runId, executionId.toString(), true,
                RuntimeRecoveryPort.TerminalSignal.NONE), NOW);

        verify(mutation).bindRecoveredExecution(runId, runtimeId, executionId.toString(), NOW);
        verify(mutation, never()).settleRecoveredExecution(any(), any(), any(), any(), any(), any());
    }

    @Test
    void leavesUnknownAcceptanceUnchangedAndNeverMutates() {
        UUID runId = UUID.randomUUID();
        when(state.findRecoveryState(runId)).thenReturn(Optional.of(
                new RuntimeRecoveryStatePort.RecoveryState(runId, runtimeId, null, RunStatus.DISPATCHING)));

        projection.project(recovery(runId, "pi-reserved", false,
                RuntimeRecoveryPort.TerminalSignal.NONE), NOW);

        verifyNoInteractions(mutation);
    }

    @Test
    void settlesCompletedExecutionAndAcceptsAnIdempotentAlreadyTerminalRead() {
        UUID runId = UUID.randomUUID();
        String executionId = "pi-execution-1";
        when(state.findRecoveryState(runId)).thenReturn(Optional.of(
                new RuntimeRecoveryStatePort.RecoveryState(runId, runtimeId, executionId, RunStatus.RUNNING)));
        when(mutation.settleRecoveredExecution(runId, runtimeId, executionId,
                RuntimeRecoveryPort.TerminalSignal.COMPLETED, NOW, NOW)).thenReturn(true);

        projection.project(recovery(runId, executionId, true,
                RuntimeRecoveryPort.TerminalSignal.COMPLETED), NOW);

        verify(mutation).settleRecoveredExecution(runId, runtimeId, executionId,
                RuntimeRecoveryPort.TerminalSignal.COMPLETED, NOW, NOW);
    }

    @Test
    void preservesAbortedTerminalEvidenceWithoutAssumingCancelledStatus() {
        UUID runId = UUID.randomUUID();
        String executionId = "pi-aborted";
        when(state.findRecoveryState(runId)).thenReturn(Optional.of(
                new RuntimeRecoveryStatePort.RecoveryState(runId, runtimeId, executionId, RunStatus.RUNNING)));
        when(mutation.settleRecoveredExecution(runId, runtimeId, executionId,
                RuntimeRecoveryPort.TerminalSignal.ABORTED, NOW, NOW)).thenReturn(true);

        projection.project(recovery(runId, executionId, true,
                RuntimeRecoveryPort.TerminalSignal.ABORTED), NOW);

        verify(mutation).settleRecoveredExecution(runId, runtimeId, executionId,
                RuntimeRecoveryPort.TerminalSignal.ABORTED, NOW, NOW);
    }

    @Test
    void keepsAcceptedAmbiguousExecutionUnsettledAndOnlyBindsItsIdentity() {
        UUID runId = UUID.randomUUID();
        String executionId = "pi-ambiguous";
        when(state.findRecoveryState(runId)).thenReturn(Optional.of(
                new RuntimeRecoveryStatePort.RecoveryState(runId, runtimeId, null, RunStatus.DISPATCHING)),
                Optional.of(new RuntimeRecoveryStatePort.RecoveryState(
                        runId, runtimeId, executionId, RunStatus.RUNNING)));
        when(mutation.bindRecoveredExecution(runId, runtimeId, executionId, NOW)).thenReturn(true);

        projection.project(recovery(runId, executionId, true,
                RuntimeRecoveryPort.TerminalSignal.AMBIGUOUS), NOW);

        verify(mutation).bindRecoveredExecution(runId, runtimeId, executionId, NOW);
        verify(mutation, never()).settleRecoveredExecution(any(), any(), any(), any(), any(), any());
    }

    @Test
    void rejectsMissingOrMismatchedDurableIdentityBeforeMutation() {
        UUID runId = UUID.randomUUID();
        when(state.findRecoveryState(runId)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> projection.project(recovery(runId, "pi-1", true,
                RuntimeRecoveryPort.TerminalSignal.NONE), NOW))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("pi-recovery-run-missing");

        UUID otherRun = UUID.randomUUID();
        when(state.findRecoveryState(runId)).thenReturn(Optional.of(
                new RuntimeRecoveryStatePort.RecoveryState(runId, UUID.randomUUID(), null, RunStatus.DISPATCHING)));
        assertThatThrownBy(() -> projection.project(recovery(runId, "pi-1", true,
                RuntimeRecoveryPort.TerminalSignal.NONE), NOW))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("pi-recovery-runtime-mismatch");
        verifyNoInteractions(mutation);
        assertThat(otherRun).isNotEqualTo(runId);
    }

    @Test
    void failsClosedWhenAnOptimisticBindingCannotBeConfirmed() {
        UUID runId = UUID.randomUUID();
        String executionId = "pi-unconfirmed";
        when(state.findRecoveryState(runId)).thenReturn(Optional.of(
                new RuntimeRecoveryStatePort.RecoveryState(runId, runtimeId, null, RunStatus.DISPATCHING)),
                Optional.of(new RuntimeRecoveryStatePort.RecoveryState(
                        runId, runtimeId, null, RunStatus.DISPATCHING)));
        when(mutation.bindRecoveredExecution(runId, runtimeId, executionId, NOW)).thenReturn(false);

        assertThatThrownBy(() -> projection.project(recovery(runId, executionId, true,
                RuntimeRecoveryPort.TerminalSignal.NONE), NOW))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("pi-recovery-bind-not-confirmed");
    }

    private RuntimeRecoveryPort.RecoveryResult recovery(UUID runId, String executionId,
                                                         boolean accepted,
                                                         RuntimeRecoveryPort.TerminalSignal signal) {
        return new RuntimeRecoveryPort.RecoveryResult(runId, runtimeId, executionId, accepted, signal);
    }
}
