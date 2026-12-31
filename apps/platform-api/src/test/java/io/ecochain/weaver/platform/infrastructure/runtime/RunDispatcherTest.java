package io.ecochain.weaver.platform.infrastructure.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.application.pool.ConversationStickyService;
import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionStrategy;
import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionRequest;
import io.ecochain.weaver.platform.application.runtime.RuntimeBindingAuthority;
import io.ecochain.weaver.platform.application.runtime.RuntimeAdmissionGate;
import io.ecochain.weaver.platform.application.runtime.RuntimeCancellationRequest;
import io.ecochain.weaver.platform.application.runtime.RuntimeDispatchSnapshotPort;
import io.ecochain.weaver.platform.domain.model.Run;
import io.ecochain.weaver.platform.domain.model.RunStatus;
import io.ecochain.weaver.platform.domain.repository.OutboxRepository;
import io.ecochain.weaver.platform.domain.repository.PlatformRepository;
import io.ecochain.weaver.platform.domain.repository.RunRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RunDispatcherTest {
    private static final Instant NOW = Instant.parse("2026-09-05T00:00:00Z");
    private static final Duration LEASE = Duration.ofSeconds(30);
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private RunRepository runs;
    private OutboxRepository outbox;
    private PlatformRepository platform;
    private RuntimeDispatchSnapshotPort snapshots;
    private RuntimeExecutionStrategy runtime;
    private RuntimeAdmissionGate admission;
    private ConversationStickyService sticky;
    private RunDispatcher dispatcher;
    private String owner;

    @BeforeEach
    void setUp() {
        runs = mock(RunRepository.class);
        outbox = mock(OutboxRepository.class);
        platform = mock(PlatformRepository.class);
        snapshots = mock(RuntimeDispatchSnapshotPort.class);
        runtime = mock(RuntimeExecutionStrategy.class);
        admission = mock(RuntimeAdmissionGate.class);
        sticky = mock(ConversationStickyService.class);
        when(sticky.applySticky(org.mockito.ArgumentMatchers.any())).thenAnswer(invocation -> invocation.getArgument(0));
        dispatcher = new RunDispatcher(runs, outbox, platform, snapshots, runtime, new ObjectMapper(),
                Clock.fixed(NOW, ZoneOffset.UTC), admission, sticky, LEASE, TIMEOUT, 10);
        when(admission.acquireClaimed(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any())).thenAnswer(invocation -> {
            UUID runtimeId = invocation.getArgument(0);
            UUID runId = invocation.getArgument(1);
            long fence = invocation.getArgument(2);
            return Optional.of(new RuntimeAdmissionGate.Acquisition(
                    new RuntimeAdmissionGate.Capability(runtimeId, runId, fence, 1), true));
        });
        ArgumentCaptor<String> ownerCaptor = ArgumentCaptor.forClass(String.class);
        dispatcher.claim();
        verify(outbox).claim(ownerCaptor.capture(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        owner = ownerCaptor.getValue();
        clearInvocations(outbox);
    }

    @Test
    void dispatchesTheClaimedRunWithItsOriginalIdentityAndFencingToken() {
        UUID runId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        Run claimed = run(runId, RunStatus.DISPATCHING, null);
        DispatchFixture data = dispatchData(claimed, 7);
        OutboxRepository.WorkItem work = work(eventId, runId, "run.dispatch", "{}", 13, 1);
        when(runs.claimDispatchable(runId, owner, LEASE, NOW)).thenReturn(Optional.of(claimed));
        when(snapshots.load(runId)).thenReturn(Optional.of(snapshot(data)));
        when(runtime.dispatch(request(data), TIMEOUT)).thenReturn(new RuntimeExecutionStrategy.DispatchOutcome(
                RuntimeExecutionStrategy.DispatchStatus.ACCEPTED, "session-1"));
        when(platform.bindAccepted(runId, owner, 7, "session-1", NOW)).thenReturn(true);
        when(outbox.publish(eventId, owner, 13, NOW)).thenReturn(true);

        dispatcher.process(work);

        verify(snapshots).load(runId);
        verify(runtime).dispatch(request(data), TIMEOUT);
        verify(platform).bindAccepted(runId, owner, 7, "session-1", NOW);
        verify(admission).settle(new RuntimeAdmissionGate.Capability(claimed.runtimeId(), runId, 7, 1),
                RuntimeAdmissionGate.Settlement.ACCEPTED);
        verify(outbox).publish(eventId, owner, 13, NOW);
        verify(outbox, never()).retry(eventId, owner, 13, NOW.plusSeconds(2));
    }

    @Test
    void exactUnknownCapabilityReplayNeverCallsRuntimeAgain() {
        UUID runId = UUID.randomUUID(), eventId = UUID.randomUUID();
        Run claimed = run(runId, RunStatus.DISPATCHING, null);
        DispatchFixture data = dispatchData(claimed, 3);
        when(runs.claimDispatchable(runId, owner, LEASE, NOW)).thenReturn(Optional.of(claimed));
        when(snapshots.load(runId)).thenReturn(Optional.of(snapshot(data)));
        when(admission.acquireClaimed(claimed.runtimeId(), runId, 3, owner, NOW)).thenReturn(Optional.of(
                new RuntimeAdmissionGate.Acquisition(
                        new RuntimeAdmissionGate.Capability(claimed.runtimeId(), runId, 3, 8), false)));

        dispatcher.process(work(eventId, runId, "run.dispatch", "{}", 5, 1));

        verify(runtime, never()).dispatch(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        verify(outbox).retry(eventId, owner, 5, NOW.plusSeconds(2));
    }

    @Test
    void recoveryOwnedDispatchKeepsCapabilityUnknown() {
        UUID runId = UUID.randomUUID(), eventId = UUID.randomUUID();
        Run claimed = run(runId, RunStatus.DISPATCHING, null);
        DispatchFixture data = dispatchData(claimed, 3);
        when(runs.claimDispatchable(runId, owner, LEASE, NOW)).thenReturn(Optional.of(claimed));
        when(snapshots.load(runId)).thenReturn(Optional.of(snapshot(data)));
        when(runtime.dispatch(request(data), TIMEOUT)).thenReturn(new RuntimeExecutionStrategy.DispatchOutcome(
                RuntimeExecutionStrategy.DispatchStatus.RECOVERY_OWNED, "execution-unknown"));
        when(outbox.publish(eventId, owner, 5, NOW)).thenReturn(true);

        dispatcher.process(work(eventId, runId, "run.dispatch", "{}", 5, 1));

        verify(admission, never()).settle(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        verify(outbox).publish(eventId, owner, 5, NOW);
    }

    @Test
    void reschedulesWithBackoffWhenRuntimeSubmitFails() {
        UUID runId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        Run claimed = run(runId, RunStatus.DISPATCHING, null);
        DispatchFixture data = dispatchData(claimed, 3);
        OutboxRepository.WorkItem work = work(eventId, runId, "run.dispatch", "{}", 5, 2);
        when(runs.claimDispatchable(runId, owner, LEASE, NOW)).thenReturn(Optional.of(claimed));
        when(snapshots.load(runId)).thenReturn(Optional.of(snapshot(data)));
        when(runtime.dispatch(request(data), TIMEOUT)).thenThrow(new IllegalStateException("runtime unavailable"));

        dispatcher.process(work);

        verify(outbox).retry(eventId, owner, 5, NOW.plusSeconds(4));
        verify(platform, never()).bindAccepted(runId, owner, 3, "session-1", NOW);
        verify(outbox, never()).publish(eventId, owner, 5, NOW);
    }

    @Test
    void acknowledgesRecoveryOwnedDispatchWithoutBindingAnUnconfirmedExecution() {
        UUID runId = UUID.randomUUID(), eventId = UUID.randomUUID();
        Run claimed = run(runId, RunStatus.DISPATCHING, null);
        DispatchFixture data = dispatchData(claimed, 3);
        when(runs.claimDispatchable(runId, owner, LEASE, NOW)).thenReturn(Optional.of(claimed));
        when(snapshots.load(runId)).thenReturn(Optional.of(snapshot(data)));
        when(runtime.dispatch(request(data), TIMEOUT)).thenReturn(new RuntimeExecutionStrategy.DispatchOutcome(
                RuntimeExecutionStrategy.DispatchStatus.RECOVERY_OWNED, "intended-session"));
        when(outbox.publish(eventId, owner, 5, NOW)).thenReturn(true);

        dispatcher.process(work(eventId, runId, "run.dispatch", "{}", 5, 1));

        verify(platform, never()).bindAccepted(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        verify(outbox).publish(eventId, owner, 5, NOW);
    }

    @Test
    void keepsRetryBeforeSideEffectDispatchUnpublished() {
        UUID runId = UUID.randomUUID(), eventId = UUID.randomUUID();
        Run claimed = run(runId, RunStatus.DISPATCHING, null);
        DispatchFixture data = dispatchData(claimed, 3);
        when(runs.claimDispatchable(runId, owner, LEASE, NOW)).thenReturn(Optional.of(claimed));
        when(snapshots.load(runId)).thenReturn(Optional.of(snapshot(data)));
        when(runtime.dispatch(request(data), TIMEOUT)).thenReturn(new RuntimeExecutionStrategy.DispatchOutcome(
                RuntimeExecutionStrategy.DispatchStatus.RETRY_BEFORE_SIDE_EFFECT, null));

        dispatcher.process(work(eventId, runId, "run.dispatch", "{}", 5, 1));

        verify(admission).settle(new RuntimeAdmissionGate.Capability(claimed.runtimeId(), runId, 3, 1),
                RuntimeAdmissionGate.Settlement.RETRY_BEFORE_SIDE_EFFECT);
        verify(outbox).retry(eventId, owner, 5, NOW.plusSeconds(2));
        verify(outbox, never()).publish(eventId, owner, 5, NOW);
    }

    @ParameterizedTest
    @EnumSource(ClaimedRunDrift.class)
    void rejectsSnapshotThatDriftsFromTheClaimedRunBeforeCallingRuntime(ClaimedRunDrift drift) {
        UUID runId = UUID.randomUUID(), eventId = UUID.randomUUID();
        Run claimed = run(runId, RunStatus.DISPATCHING, null);
        Run drifted = drift.apply(claimed);
        when(runs.claimDispatchable(runId, owner, LEASE, NOW)).thenReturn(Optional.of(claimed));
        when(snapshots.load(runId)).thenReturn(Optional.of(snapshot(dispatchData(drifted, 3))));

        dispatcher.process(work(eventId, runId, "run.dispatch", "{}", 5, 1));

        verify(runtime, never()).dispatch(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());
        verify(outbox).retry(eventId, owner, 5, NOW.plusSeconds(2));
        verify(outbox, never()).publish(eventId, owner, 5, NOW);
    }

    @Test
    void acceptsCanonicalJsonEquivalentToTheClaimedInput() {
        UUID runId = UUID.randomUUID(), eventId = UUID.randomUUID();
        Run claimed = run(runId, RunStatus.DISPATCHING, null);
        Run loaded = new Run(claimed.id(), claimed.deploymentRevisionId(), claimed.agentVersionId(),
                claimed.runtimeId(), "{ }", claimed.status(), claimed.sessionId(), claimed.stateVersion(), NOW, NOW);
        DispatchFixture data = dispatchData(loaded, 3);
        when(runs.claimDispatchable(runId, owner, LEASE, NOW)).thenReturn(Optional.of(claimed));
        when(snapshots.load(runId)).thenReturn(Optional.of(snapshot(data)));
        when(runtime.dispatch(request(data), TIMEOUT)).thenReturn(new RuntimeExecutionStrategy.DispatchOutcome(
                RuntimeExecutionStrategy.DispatchStatus.ACCEPTED, "session-1"));
        when(platform.bindAccepted(runId, owner, 3, "session-1", NOW)).thenReturn(true);
        when(outbox.publish(eventId, owner, 5, NOW)).thenReturn(true);

        dispatcher.process(work(eventId, runId, "run.dispatch", "{}", 5, 1));

        verify(runtime).dispatch(request(data), TIMEOUT);
        verify(outbox).publish(eventId, owner, 5, NOW);
    }

    @Test
    void publishesCancellationOnlyAfterTheAuthenticatedRuntimeCallReturns() {
        UUID runId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        Instant requestedAt = Instant.parse("2026-09-04T23:59:00Z");
        Run running = run(runId, RunStatus.RUNNING, "session-1");
        DispatchFixture data = dispatchData(running, 9);
        String payload = "{\"requestedAt\":\"" + requestedAt + "\",\"reason\":\"operator request\"}";
        OutboxRepository.WorkItem work = work(eventId, runId, "run.cancel", payload, 11, 1);
        when(snapshots.load(runId)).thenReturn(Optional.of(snapshot(data)));
        when(runtime.cancel(cancellation(data, requestedAt, "operator request"), TIMEOUT)).thenReturn(
                new RuntimeExecutionStrategy.CancelOutcome(RuntimeExecutionStrategy.CancelStatus.DELIVERED));
        when(outbox.publish(eventId, owner, 11, NOW)).thenReturn(true);

        dispatcher.process(work);

        verify(snapshots).load(runId);
        verify(runtime).cancel(cancellation(data, requestedAt, "operator request"), TIMEOUT);
        verify(admission, never()).acquireClaimed(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any());
        verify(outbox).publish(eventId, owner, 11, NOW);
    }

    @Test
    void rejectsCancellationSnapshotForAnotherAggregateBeforeCallingRuntime() {
        UUID runId = UUID.randomUUID(), eventId = UUID.randomUUID();
        DispatchFixture data = dispatchData(
                run(UUID.randomUUID(), RunStatus.RUNNING, "session-1"), 9);
        when(snapshots.load(runId)).thenReturn(Optional.of(snapshot(data)));

        dispatcher.process(work(eventId, runId, "run.cancel",
                "{\"requestedAt\":\"2026-09-04T23:59:00Z\",\"reason\":\"operator request\"}", 11, 1));

        verify(runtime, never()).cancel(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());
        verify(outbox).retry(eventId, owner, 11, NOW.plusSeconds(2));
        verify(outbox, never()).publish(eventId, owner, 11, NOW);
    }

    @Test
    void rejectsCancellationReasonsOutsideTheRuntimeContractBeforeCallingRuntime() {
        UUID runId = UUID.randomUUID();
        Instant requestedAt = Instant.parse("2026-09-04T23:59:00Z");
        DispatchFixture data = dispatchData(run(runId, RunStatus.RUNNING, "session-1"), 9);
        when(snapshots.load(runId)).thenReturn(Optional.of(snapshot(data)));
        String requestedAtJson = "\"requestedAt\":\"" + requestedAt + "\"";
        String[] invalidPayloads = {
                "{" + requestedAtJson + "}",
                "{" + requestedAtJson + ",\"reason\":\"   \"}",
                "{" + requestedAtJson + ",\"reason\":\"" + "x".repeat(501) + "\"}",
                "{" + requestedAtJson + ",\"reason\":\"operator\\nrequest\"}"
        };

        for (String payload : invalidPayloads) {
            UUID eventId = UUID.randomUUID();
            dispatcher.process(work(eventId, runId, "run.cancel", payload, 11, 1));
            verify(outbox).retry(eventId, owner, 11, NOW.plusSeconds(2));
            verify(outbox, never()).publish(eventId, owner, 11, NOW);
        }
        verify(runtime, never()).cancel(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());
    }

    @Test
    void cancellationReasonValidationAcceptsTheSchemaLimitAndRejectsInvalidValues() {
        DispatchFixture data = dispatchData(
                run(UUID.randomUUID(), RunStatus.RUNNING, "session-1"), 9);

        assertThat(cancellation(data, NOW, "x".repeat(500)).reason()).hasSize(500);
        for (String reason : new String[]{null, "", "   ", "x".repeat(501), "operator\nrequest"}) {
            assertThatThrownBy(() -> cancellation(data, NOW, reason))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void keepsCancellationUnpublishedWhenRuntimeRejectsIt() {
        UUID runId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        Instant requestedAt = Instant.parse("2026-09-04T23:59:00Z");
        Run running = run(runId, RunStatus.RUNNING, "session-1");
        DispatchFixture data = dispatchData(running, 9);
        OutboxRepository.WorkItem work = work(eventId, runId, "run.cancel",
                "{\"requestedAt\":\"" + requestedAt + "\",\"reason\":\"operator request\"}", 11, 1);
        when(snapshots.load(runId)).thenReturn(Optional.of(snapshot(data)));
        doThrow(new IllegalStateException("runtime unavailable"))
                .when(runtime).cancel(cancellation(data, requestedAt, "operator request"), TIMEOUT);

        dispatcher.process(work);

        verify(outbox).retry(eventId, owner, 11, NOW.plusSeconds(2));
        verify(outbox, never()).publish(eventId, owner, 11, NOW);
    }

    @Test
    void acknowledgesRecoveryOwnedCancellationWithoutInventingAPlatformState() {
        UUID runId = UUID.randomUUID(), eventId = UUID.randomUUID();
        Instant requestedAt = Instant.parse("2026-09-04T23:59:00Z");
        Run running = run(runId, RunStatus.RUNNING, "session-1");
        DispatchFixture data = dispatchData(running, 9);
        when(snapshots.load(runId)).thenReturn(Optional.of(snapshot(data)));
        when(runtime.cancel(cancellation(data, requestedAt, "operator request"), TIMEOUT)).thenReturn(
                new RuntimeExecutionStrategy.CancelOutcome(RuntimeExecutionStrategy.CancelStatus.RECOVERY_OWNED));
        when(outbox.publish(eventId, owner, 11, NOW)).thenReturn(true);

        dispatcher.process(work(eventId, runId, "run.cancel",
                "{\"requestedAt\":\"" + requestedAt + "\",\"reason\":\"operator request\"}", 11, 1));

        verify(platform, never()).cancelBeforeExecution(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.any());
        verify(outbox).publish(eventId, owner, 11, NOW);
    }

    @Test
    void keepsRetryBeforeSideEffectCancellationUnpublished() {
        UUID runId = UUID.randomUUID(), eventId = UUID.randomUUID();
        Instant requestedAt = Instant.parse("2026-09-04T23:59:00Z");
        Run running = run(runId, RunStatus.RUNNING, "session-1");
        DispatchFixture data = dispatchData(running, 9);
        when(snapshots.load(runId)).thenReturn(Optional.of(snapshot(data)));
        when(runtime.cancel(cancellation(data, requestedAt, "operator request"), TIMEOUT)).thenReturn(
                new RuntimeExecutionStrategy.CancelOutcome(
                        RuntimeExecutionStrategy.CancelStatus.RETRY_BEFORE_SIDE_EFFECT));

        dispatcher.process(work(eventId, runId, "run.cancel",
                "{\"requestedAt\":\"" + requestedAt + "\",\"reason\":\"operator request\"}", 11, 1));

        verify(outbox).retry(eventId, owner, 11, NOW.plusSeconds(2));
        verify(outbox, never()).publish(eventId, owner, 11, NOW);
    }

    @Test
    void nativeCancellationBeforePromptAtomicallyTerminatesTheDispatchingRun() {
        UUID runId = UUID.randomUUID(), eventId = UUID.randomUUID();
        Instant requestedAt = Instant.parse("2026-09-04T23:59:00Z");
        Run dispatching = run(runId, RunStatus.DISPATCHING, null);
        DispatchFixture data = nativeDispatchData(dispatching, 9);
        OutboxRepository.WorkItem work = work(eventId, runId, "run.cancel",
                "{\"requestedAt\":\"" + requestedAt + "\",\"reason\":\"operator request\"}", 11, 1);
        when(snapshots.load(runId)).thenReturn(Optional.of(snapshot(data)));
        when(runtime.cancel(cancellation(data, requestedAt, "operator request"), TIMEOUT)).thenReturn(
                new RuntimeExecutionStrategy.CancelOutcome(
                        RuntimeExecutionStrategy.CancelStatus.CANCELLED_BEFORE_EXECUTION));
        when(platform.cancelBeforeExecution(runId, dispatching.stateVersion(), requestedAt)).thenReturn(true);
        when(outbox.publish(eventId, owner, 11, NOW)).thenReturn(true);

        dispatcher.process(work);

        verify(platform).cancelBeforeExecution(runId, dispatching.stateVersion(), requestedAt);
        verify(outbox).publish(eventId, owner, 11, NOW);
    }

    @Test
    void acceptedNativeCancellationDoesNotInventAPlatformTerminalState() {
        UUID runId = UUID.randomUUID(), eventId = UUID.randomUUID();
        Instant requestedAt = Instant.parse("2026-09-04T23:59:00Z");
        Run running = run(runId, RunStatus.RUNNING, UUID.randomUUID().toString());
        DispatchFixture data = nativeDispatchData(running, 9);
        OutboxRepository.WorkItem work = work(eventId, runId, "run.cancel",
                "{\"requestedAt\":\"" + requestedAt + "\",\"reason\":\"operator request\"}", 11, 1);
        when(snapshots.load(runId)).thenReturn(Optional.of(snapshot(data)));
        when(runtime.cancel(cancellation(data, requestedAt, "operator request"), TIMEOUT)).thenReturn(
                new RuntimeExecutionStrategy.CancelOutcome(RuntimeExecutionStrategy.CancelStatus.DELIVERED));
        when(outbox.publish(eventId, owner, 11, NOW)).thenReturn(true);

        dispatcher.process(work);

        verify(platform, never()).cancelBeforeExecution(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.any());
        verify(platform, never()).completeRun(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());
        verify(outbox).publish(eventId, owner, 11, NOW);
    }

    @Test
    void terminalRunSettlesCancellationWithoutCallingEitherRuntimePath() {
        UUID runId = UUID.randomUUID(), eventId = UUID.randomUUID();
        Instant requestedAt = Instant.parse("2026-09-04T23:59:00Z");
        Run succeeded = run(runId, RunStatus.SUCCEEDED, UUID.randomUUID().toString());
        DispatchFixture data = nativeDispatchData(succeeded, 9);
        OutboxRepository.WorkItem work = work(eventId, runId, "run.cancel",
                "{\"requestedAt\":\"" + requestedAt + "\",\"reason\":\"late request\"}", 11, 1);
        when(snapshots.load(runId)).thenReturn(Optional.of(snapshot(data)));
        when(outbox.publish(eventId, owner, 11, NOW)).thenReturn(true);

        dispatcher.process(work);

        verify(runtime, never()).cancel(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        verify(outbox).publish(eventId, owner, 11, NOW);
    }

    private static Run run(UUID runId, RunStatus status, String sessionId) {
        return new Run(runId, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "{}",
                status, sessionId, 1, NOW, NOW);
    }

    private enum ClaimedRunDrift {
        RUN_ID,
        DEPLOYMENT_REVISION_ID,
        AGENT_VERSION_ID,
        RUNTIME_ID,
        INPUT_JSON,
        INVALID_INPUT_JSON,
        STATUS,
        SESSION_ID,
        STATE_VERSION;

        Run apply(Run claimed) {
            return new Run(
                    this == RUN_ID ? UUID.randomUUID() : claimed.id(),
                    this == DEPLOYMENT_REVISION_ID ? UUID.randomUUID() : claimed.deploymentRevisionId(),
                    this == AGENT_VERSION_ID ? UUID.randomUUID() : claimed.agentVersionId(),
                    this == RUNTIME_ID ? UUID.randomUUID() : claimed.runtimeId(),
                    this == INPUT_JSON ? "{\"changed\":true}" : this == INVALID_INPUT_JSON ? "{" : claimed.inputJson(),
                    this == STATUS ? RunStatus.QUEUED : claimed.status(),
                    this == SESSION_ID ? "other-execution" : claimed.sessionId(),
                    this == STATE_VERSION ? claimed.stateVersion() + 1 : claimed.stateVersion(),
                    claimed.createdAt(), claimed.updatedAt());
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(longs = {1, 2})
    void definiteRejectionSettlesOnlyWithConfirmedNonAcceptance(long fence) {
        UUID runId = UUID.randomUUID(), eventId = UUID.randomUUID();
        Run claimed = run(runId, RunStatus.DISPATCHING, null);
        var data = dispatchData(claimed, fence);
        when(runs.claimDispatchable(runId, owner, LEASE, NOW)).thenReturn(Optional.of(claimed));
        when(snapshots.load(runId)).thenReturn(Optional.of(snapshot(data)));
        when(runtime.dispatch(request(data), TIMEOUT)).thenReturn(new RuntimeExecutionStrategy.DispatchOutcome(
                RuntimeExecutionStrategy.DispatchStatus.REJECTED_BEFORE_ACCEPTANCE, null));
        var capability = new RuntimeAdmissionGate.Capability(claimed.runtimeId(), runId, fence, 1);
        when(admission.rejectBeforeAcceptance(capability, owner, claimed.stateVersion(), NOW)).thenReturn(true);
        when(outbox.publish(eventId, owner, 13, NOW)).thenReturn(true);
        dispatcher.process(work(eventId, runId, "run.dispatch", "{}", 13, 1));
        verify(admission).rejectBeforeAcceptance(capability, owner, claimed.stateVersion(), NOW);
        verify(snapshots).load(runId);
        verify(outbox).publish(eventId, owner, 13, NOW);
        verify(outbox, never()).retry(eventId, owner, 13, NOW.plusSeconds(2));
        org.mockito.Mockito.verifyNoMoreInteractions(platform);
    }

    @Test
    void rejectionAfterAmbiguousPriorAttemptStaysRetryable() {
        UUID runId = UUID.randomUUID(), eventId = UUID.randomUUID();
        Run claimed = run(runId, RunStatus.DISPATCHING, null);
        var data = dispatchData(claimed, 2);
        when(runs.claimDispatchable(runId, owner, LEASE, NOW)).thenReturn(Optional.of(claimed));
        when(snapshots.load(runId)).thenReturn(Optional.of(snapshot(data)));
        when(runtime.dispatch(request(data), TIMEOUT)).thenReturn(new RuntimeExecutionStrategy.DispatchOutcome(
                RuntimeExecutionStrategy.DispatchStatus.REJECTED_BEFORE_ACCEPTANCE, null));
        dispatcher.process(work(eventId, runId, "run.dispatch", "{}", 13, 2));
        verify(outbox).retry(eventId, owner, 13, NOW.plusSeconds(4));
        verify(outbox, never()).publish(eventId, owner, 13, NOW);
        verify(snapshots).load(runId);
        org.mockito.Mockito.verifyNoMoreInteractions(platform);
    }

    @Test
    void lostRejectionCasOrPublishNeverAcknowledgesTheWrongOutboxAttempt() {
        UUID runId = UUID.randomUUID(), eventId = UUID.randomUUID();
        Run claimed = run(runId, RunStatus.DISPATCHING, null);
        var data = dispatchData(claimed, 1);
        when(runs.claimDispatchable(runId, owner, LEASE, NOW)).thenReturn(Optional.of(claimed));
        when(snapshots.load(runId)).thenReturn(Optional.of(snapshot(data)));
        when(runtime.dispatch(request(data), TIMEOUT)).thenReturn(new RuntimeExecutionStrategy.DispatchOutcome(
                RuntimeExecutionStrategy.DispatchStatus.REJECTED_BEFORE_ACCEPTANCE, null));
        var capability = new RuntimeAdmissionGate.Capability(claimed.runtimeId(), runId, 1, 1);
        when(admission.rejectBeforeAcceptance(capability, owner, claimed.stateVersion(), NOW)).thenReturn(false);
        dispatcher.process(work(eventId, runId, "run.dispatch", "{}", 13, 1));
        verify(outbox, never()).publish(eventId, owner, 13, NOW);
        verify(outbox).retry(eventId, owner, 13, NOW.plusSeconds(2));
        clearInvocations(outbox);
        when(admission.rejectBeforeAcceptance(capability, owner, claimed.stateVersion(), NOW)).thenReturn(true);
        when(outbox.publish(eventId, owner, 13, NOW)).thenReturn(false);
        dispatcher.process(work(eventId, runId, "run.dispatch", "{}", 13, 1));
        verify(outbox).publish(eventId, owner, 13, NOW);
        verify(outbox).retry(eventId, owner, 13, NOW.plusSeconds(2));
    }

    private static DispatchFixture dispatchData(Run run, long fencingToken) {
        RuntimeExecutionRequest request = new RuntimeExecutionRequest(run.id(), run.deploymentRevisionId(),
                run.agentVersionId(), run.runtimeId(), run.inputJson(), "http://runtime.example",
                "oci://registry/agent:1", "sha256:" + "a".repeat(64), "{}", "{}",
                run.stateVersion(), fencingToken, run.sessionId(), RuntimeBindingAuthority.GATEWAY);
        return new DispatchFixture(run, request);
    }

    private static RuntimeExecutionRequest request(DispatchFixture data) {
        return data.request();
    }

    private static RuntimeDispatchSnapshotPort.RuntimeDispatchSnapshot snapshot(DispatchFixture data) {
        return new RuntimeDispatchSnapshotPort.RuntimeDispatchSnapshot(data.request(), data.run().status());
    }

    private static RuntimeCancellationRequest cancellation(DispatchFixture data,
                                                            Instant requestedAt, String reason) {
        return new RuntimeCancellationRequest(data.request(), requestedAt, reason);
    }

    private static DispatchFixture nativeDispatchData(Run run, long fencingToken) {
        RuntimeExecutionRequest request = new RuntimeExecutionRequest(run.id(), run.deploymentRevisionId(),
                run.agentVersionId(), run.runtimeId(), run.inputJson(), "http://127.0.0.1:2026",
                "oci://registry/agent:1", "sha256:" + "a".repeat(64), "{}", "{}",
                run.stateVersion(), fencingToken, run.sessionId(),
                RuntimeBindingAuthority.DURABLE_EXECUTION_PORT);
        return new DispatchFixture(run, request);
    }

    private record DispatchFixture(Run run, RuntimeExecutionRequest request) { }

    private static OutboxRepository.WorkItem work(UUID eventId, UUID runId, String eventType,
                                                   String payload, long fencingToken, int attemptCount) {
        return new OutboxRepository.WorkItem(eventId, runId, eventType, payload, fencingToken, attemptCount);
    }
}
