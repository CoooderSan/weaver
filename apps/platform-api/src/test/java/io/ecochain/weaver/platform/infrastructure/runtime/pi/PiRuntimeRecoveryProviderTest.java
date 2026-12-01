package io.ecochain.weaver.platform.infrastructure.runtime.pi;

import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryPort;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PiRuntimeRecoveryProviderTest {
    private final UUID runtimeId = UUID.randomUUID();
    private final PiRuntimeRecoveryTransport transport = mock(PiRuntimeRecoveryTransport.class);
    private final PiRuntimeRecoveryProvider provider = new PiRuntimeRecoveryProvider(runtimeId, transport);

    @Test
    void returnsBoundedImmutableCandidatesAndReconcilesOnlyTheRequestedRun() {
        UUID runId = UUID.randomUUID();
        when(transport.recoveryCandidates(8)).thenReturn(List.of(runId));
        var observation = new RuntimeRecoveryPort.RecoveryResult(runId, runtimeId,
                "pi-execution-1", true, RuntimeRecoveryPort.TerminalSignal.NONE);
        when(transport.reconcile(runId)).thenReturn(observation);

        List<UUID> candidates = provider.recoveryCandidates(8);

        assertThat(candidates).containsExactly(runId);
        assertThatThrownBy(() -> candidates.add(UUID.randomUUID()))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThat(provider.recover(runId)).isEqualTo(observation);
        verify(transport).reconcile(runId);
    }

    @Test
    void carriesCancellationAndAmbiguousTerminalEvidenceWithoutAnyReplayOperation() {
        UUID cancelled = UUID.randomUUID();
        UUID unknown = UUID.randomUUID();
        var aborted = new RuntimeRecoveryPort.RecoveryResult(cancelled, runtimeId,
                "pi-cancelled", true, RuntimeRecoveryPort.TerminalSignal.ABORTED);
        var ambiguous = new RuntimeRecoveryPort.RecoveryResult(unknown, runtimeId,
                "pi-unknown", true, RuntimeRecoveryPort.TerminalSignal.AMBIGUOUS);
        when(transport.reconcile(cancelled)).thenReturn(aborted);
        when(transport.reconcile(unknown)).thenReturn(ambiguous);

        assertThat(provider.recover(cancelled).terminalSignal())
                .isEqualTo(RuntimeRecoveryPort.TerminalSignal.ABORTED);
        assertThat(provider.recover(unknown).terminalSignal())
                .isEqualTo(RuntimeRecoveryPort.TerminalSignal.AMBIGUOUS);
        verify(transport).reconcile(cancelled);
        verify(transport).reconcile(unknown);
    }

    @Test
    void leavesAnUnknownAcceptanceUnprojectedForLaterReconciliation() {
        UUID runId = UUID.randomUUID();
        var unknown = new RuntimeRecoveryPort.RecoveryResult(runId, runtimeId,
                "pi-reserved-execution", false, RuntimeRecoveryPort.TerminalSignal.NONE);
        when(transport.reconcile(runId)).thenReturn(unknown);

        assertThat(provider.recover(runId)).isEqualTo(unknown);
        assertThat(unknown.executionAccepted()).isFalse();
        assertThat(unknown.terminalSignal()).isEqualTo(RuntimeRecoveryPort.TerminalSignal.NONE);
    }

    @Test
    void rejectsMalformedCandidateBatchesBeforeAnyReconciliation() {
        UUID duplicate = UUID.randomUUID();
        when(transport.recoveryCandidates(2)).thenReturn(List.of(duplicate, duplicate));
        assertThatThrownBy(() -> provider.recoveryCandidates(2))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("pi recovery candidate batch is malformed");

        when(transport.recoveryCandidates(2)).thenReturn(Arrays.asList(duplicate, null));
        assertThatThrownBy(() -> provider.recoveryCandidates(2))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("pi recovery candidate batch is malformed");

        when(transport.recoveryCandidates(1)).thenReturn(List.of(UUID.randomUUID(), UUID.randomUUID()));
        assertThatThrownBy(() -> provider.recoveryCandidates(1))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("pi recovery candidate batch exceeds limit");
        verify(transport, never()).reconcile(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void failsClosedForMissingMismatchedOrUnavailableTransportObservations() {
        UUID runId = UUID.randomUUID();
        when(transport.reconcile(runId)).thenReturn(null);
        assertThatThrownBy(() -> provider.recover(runId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("pi recovery returned null result");

        when(transport.reconcile(runId)).thenReturn(new RuntimeRecoveryPort.RecoveryResult(
                UUID.randomUUID(), runtimeId, "pi-wrong-run", true, RuntimeRecoveryPort.TerminalSignal.NONE));
        assertThatThrownBy(() -> provider.recover(runId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("pi recovery returned a different Run identity");

        when(transport.reconcile(runId)).thenReturn(new RuntimeRecoveryPort.RecoveryResult(
                runId, UUID.randomUUID(), "pi-wrong-runtime", true, RuntimeRecoveryPort.TerminalSignal.NONE));
        assertThatThrownBy(() -> provider.recover(runId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("pi recovery returned a different Runtime identity");

        when(transport.reconcile(runId)).thenThrow(new IllegalStateException("transport unknown"));
        assertThatThrownBy(() -> provider.recover(runId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("transport unknown");
    }

    @Test
    void validatesBatchLimitsBeforeCallingTheTransport() {
        assertThatThrownBy(() -> provider.recoveryCandidates(0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("invalid-pi-recovery-limit");
        assertThatThrownBy(() -> provider.recoveryCandidates(1_025))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("invalid-pi-recovery-limit");
        verify(transport, never()).recoveryCandidates(org.mockito.ArgumentMatchers.anyInt());
    }
}
