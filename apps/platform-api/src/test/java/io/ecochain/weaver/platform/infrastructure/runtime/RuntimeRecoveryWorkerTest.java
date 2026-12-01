package io.ecochain.weaver.platform.infrastructure.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryPort;
import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryProjection;
import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryProvider;
import java.lang.reflect.Constructor;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;

class RuntimeRecoveryWorkerTest {
    private static final Instant NOW = Instant.parse("2026-09-07T12:00:00Z");

    @Test
    void recoverySchedulingConfigurationIsProviderNeutral() throws Exception {
        Constructor<?> constructor = RuntimeRecoveryWorker.class.getConstructor(List.class, Clock.class, int.class);
        Value batchSize = constructor.getParameters()[2].getAnnotation(Value.class);
        Scheduled schedule = RuntimeRecoveryWorker.class.getMethod("recover").getAnnotation(Scheduled.class);

        assertThat(batchSize).isNotNull();
        assertThat(batchSize.value()).isEqualTo("${weaver.platform.runtime.recovery.batch-size:32}");
        assertThat(schedule).isNotNull();
        assertThat(schedule.fixedDelayString()).isEqualTo("${weaver.platform.runtime.recovery.fixed-delay:2000}");
    }

    @Test
    void bindsTheIntendedSessionAfterHistoryRecoveryProvesPromptAcceptance() {
        UUID runId = UUID.randomUUID();
        RuntimeRecoveryPort recovery = mock(RuntimeRecoveryPort.class);
        RuntimeRecoveryProjection projection = mock(RuntimeRecoveryProjection.class);
        when(recovery.recoveryCandidates(8)).thenReturn(List.of(runId));
        when(recovery.recover(runId)).thenReturn(new RuntimeRecoveryPort.RecoveryResult(runId,
                UUID.randomUUID(), "execution-1", true, RuntimeRecoveryPort.TerminalSignal.NONE));

        new RuntimeRecoveryWorker(List.of(new RuntimeRecoveryProvider("legacy", recovery, projection)),
                Clock.fixed(NOW, ZoneOffset.UTC), 8).recover();

        verify(recovery).recover(runId);
        verify(projection).project(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(NOW));
    }

    @Test
    void oneFailedRecoveryDoesNotPreventAnotherDurableCandidateFromBinding() {
        UUID failed = UUID.randomUUID(), recoveredId = UUID.randomUUID();
        RuntimeRecoveryPort recovery = mock(RuntimeRecoveryPort.class);
        RuntimeRecoveryProjection projection = mock(RuntimeRecoveryProjection.class);
        when(recovery.recoveryCandidates(8)).thenReturn(List.of(failed, recoveredId));
        org.mockito.Mockito.doThrow(new IllegalStateException("history unavailable"))
                .when(recovery).recover(failed);
        when(recovery.recover(recoveredId)).thenReturn(new RuntimeRecoveryPort.RecoveryResult(recoveredId,
                UUID.randomUUID(), "execution-2", true, RuntimeRecoveryPort.TerminalSignal.COMPLETED));

        new RuntimeRecoveryWorker(List.of(new RuntimeRecoveryProvider("legacy", recovery, projection)),
                Clock.fixed(NOW, ZoneOffset.UTC), 8).recover();

        verify(recovery).recover(recoveredId);
        verify(projection).project(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(NOW));
    }

    @Test
    void oneProviderCandidateFailureDoesNotBlockAnotherProvider() {
        UUID failed = UUID.randomUUID(), piRun = UUID.randomUUID();
        RuntimeRecoveryPort legacy = mock(RuntimeRecoveryPort.class);
        RuntimeRecoveryProjection legacyProjection = mock(RuntimeRecoveryProjection.class);
        RuntimeRecoveryPort pi = mock(RuntimeRecoveryPort.class);
        RuntimeRecoveryProjection piProjection = mock(RuntimeRecoveryProjection.class);
        when(legacy.recoveryCandidates(8)).thenReturn(List.of(failed));
        when(legacy.recover(failed)).thenThrow(new IllegalStateException("history unavailable"));
        when(pi.recoveryCandidates(8)).thenReturn(List.of(piRun));
        when(pi.recover(piRun)).thenReturn(new RuntimeRecoveryPort.RecoveryResult(piRun,
                UUID.randomUUID(), "pi-execution", true, RuntimeRecoveryPort.TerminalSignal.NONE));

        new RuntimeRecoveryWorker(List.of(
                new RuntimeRecoveryProvider("legacy", legacy, legacyProjection),
                new RuntimeRecoveryProvider("pi", pi, piProjection)),
                Clock.fixed(NOW, ZoneOffset.UTC), 8).recover();

        verify(pi).recover(piRun);
        verify(piProjection).project(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(NOW));
    }

    @Test
    void coordinatesTwoProvidersWithoutAmbiguousPortOrProjectionInjection() {
        UUID legacyRun = UUID.randomUUID(), piRun = UUID.randomUUID();
        RuntimeRecoveryPort legacy = mock(RuntimeRecoveryPort.class);
        RuntimeRecoveryProjection legacyProjection = mock(RuntimeRecoveryProjection.class);
        RuntimeRecoveryPort pi = mock(RuntimeRecoveryPort.class);
        RuntimeRecoveryProjection piProjection = mock(RuntimeRecoveryProjection.class);
        when(legacy.recoveryCandidates(8)).thenReturn(List.of(legacyRun));
        when(pi.recoveryCandidates(8)).thenReturn(List.of(piRun));
        when(legacy.recover(legacyRun)).thenReturn(new RuntimeRecoveryPort.RecoveryResult(legacyRun,
                UUID.randomUUID(), "demo-execution", true, RuntimeRecoveryPort.TerminalSignal.NONE));
        when(pi.recover(piRun)).thenReturn(new RuntimeRecoveryPort.RecoveryResult(piRun,
                UUID.randomUUID(), "pi-execution", true, RuntimeRecoveryPort.TerminalSignal.COMPLETED));

        new RuntimeRecoveryWorker(List.of(
                new RuntimeRecoveryProvider("legacy", legacy, legacyProjection),
                new RuntimeRecoveryProvider("pi", pi, piProjection)),
                Clock.fixed(NOW, ZoneOffset.UTC), 8).recover();

        verify(legacyProjection).project(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(NOW));
        verify(piProjection).project(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(NOW));
    }

    @Test
    void oneProviderCandidateScanFailureDoesNotBlockAnotherProvider() {
        UUID piRun = UUID.randomUUID();
        RuntimeRecoveryPort legacy = mock(RuntimeRecoveryPort.class);
        RuntimeRecoveryProjection legacyProjection = mock(RuntimeRecoveryProjection.class);
        RuntimeRecoveryPort pi = mock(RuntimeRecoveryPort.class);
        RuntimeRecoveryProjection piProjection = mock(RuntimeRecoveryProjection.class);
        when(legacy.recoveryCandidates(8)).thenThrow(new IllegalStateException("journal unavailable"));
        when(pi.recoveryCandidates(8)).thenReturn(List.of(piRun));
        when(pi.recover(piRun)).thenReturn(new RuntimeRecoveryPort.RecoveryResult(piRun,
                UUID.randomUUID(), "pi-execution", true, RuntimeRecoveryPort.TerminalSignal.NONE));

        new RuntimeRecoveryWorker(List.of(
                new RuntimeRecoveryProvider("legacy", legacy, legacyProjection),
                new RuntimeRecoveryProvider("pi", pi, piProjection)),
                Clock.fixed(NOW, ZoneOffset.UTC), 8).recover();

        verify(pi).recover(piRun);
        verify(piProjection).project(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(NOW));
    }

    @Test
    void malformedCandidateBatchDoesNotAbortTheScheduledWorker() {
        UUID valid = UUID.randomUUID();
        RuntimeRecoveryPort malformed = mock(RuntimeRecoveryPort.class);
        RuntimeRecoveryProjection malformedProjection = mock(RuntimeRecoveryProjection.class);
        RuntimeRecoveryPort healthy = mock(RuntimeRecoveryPort.class);
        RuntimeRecoveryProjection healthyProjection = mock(RuntimeRecoveryProjection.class);
        when(malformed.recoveryCandidates(8)).thenReturn(java.util.Arrays.asList(null, valid));
        when(malformed.recover(valid)).thenReturn(new RuntimeRecoveryPort.RecoveryResult(valid,
                UUID.randomUUID(), "execution-1", true, RuntimeRecoveryPort.TerminalSignal.NONE));
        when(healthy.recoveryCandidates(8)).thenReturn(null);

        new RuntimeRecoveryWorker(List.of(
                new RuntimeRecoveryProvider("malformed", malformed, malformedProjection),
                new RuntimeRecoveryProvider("healthy", healthy, healthyProjection)),
                Clock.fixed(NOW, ZoneOffset.UTC), 8).recover();

        verify(malformed).recover(valid);
        verify(malformedProjection).project(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(NOW));
    }

    @Test
    void nullAndMismatchedRecoveryResultsFailClosedWithoutBlockingAHealthyCandidate() {
        UUID nullResult = UUID.randomUUID();
        UUID mismatchedResult = UUID.randomUUID();
        UUID healthy = UUID.randomUUID();
        RuntimeRecoveryPort recovery = mock(RuntimeRecoveryPort.class);
        RuntimeRecoveryProjection projection = mock(RuntimeRecoveryProjection.class);
        RuntimeRecoveryPort.RecoveryResult expected = new RuntimeRecoveryPort.RecoveryResult(healthy,
                UUID.randomUUID(), "execution-3", true, RuntimeRecoveryPort.TerminalSignal.NONE);
        when(recovery.recoveryCandidates(8)).thenReturn(List.of(nullResult, mismatchedResult, healthy));
        when(recovery.recover(nullResult)).thenReturn(null);
        when(recovery.recover(mismatchedResult)).thenReturn(new RuntimeRecoveryPort.RecoveryResult(
                UUID.randomUUID(), UUID.randomUUID(), "wrong-execution", true,
                RuntimeRecoveryPort.TerminalSignal.NONE));
        when(recovery.recover(healthy)).thenReturn(expected);

        new RuntimeRecoveryWorker(List.of(new RuntimeRecoveryProvider("legacy", recovery, projection)),
                Clock.fixed(NOW, ZoneOffset.UTC), 8).recover();

        verify(recovery).recover(healthy);
        verify(projection).project(expected, NOW);
        org.mockito.Mockito.verifyNoMoreInteractions(projection);
    }
}
