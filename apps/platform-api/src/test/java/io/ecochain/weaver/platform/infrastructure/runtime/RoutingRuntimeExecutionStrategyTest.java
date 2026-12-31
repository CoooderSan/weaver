package io.ecochain.weaver.platform.infrastructure.runtime;

import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionPort;
import io.ecochain.weaver.platform.application.runtime.RuntimeBindingAuthority;
import io.ecochain.weaver.platform.application.runtime.RuntimeCancellationRequest;
import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionRequest;
import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionStrategy;
import io.ecochain.weaver.platform.application.runtime.RuntimeRunGateway;
import io.ecochain.weaver.platform.domain.model.Run;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.lang.reflect.Modifier;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RoutingRuntimeExecutionStrategyTest {
    private static final Instant NOW = Instant.parse("2026-09-24T00:00:00Z");
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final RuntimeRunGateway gateway = mock(RuntimeRunGateway.class);
    private final RuntimeExecutionPort journal = mock(RuntimeExecutionPort.class);

    @Test
    void usesGatewayForAnUnclaimedRuntimeAndReturnsOpaqueIdentity() {
        RuntimeExecutionRequest data = dispatchData();
        when(journal.claimsRuntime(data.runtimeId())).thenReturn(false);
        when(gateway.submit(data, TIMEOUT)).thenReturn(new RuntimeRunGateway.Accepted("opaque-1"));
        var strategy = strategy();

        RuntimeExecutionStrategy.DispatchOutcome outcome = strategy.dispatch(execution(data), TIMEOUT);

        assertThat(outcome.status()).isEqualTo(RuntimeExecutionStrategy.DispatchStatus.ACCEPTED);
        assertThat(outcome.executionId()).isEqualTo("opaque-1");
        verify(journal, never()).dispatch(data);
    }

    @Test
    void explicitRefusalReleasesOnlyTheCurrentAttempt() {
        RuntimeExecutionRequest data = dispatchData();
        when(gateway.submit(data, TIMEOUT)).thenThrow(new RuntimeRunGateway.SubmitNotAcceptedException());
        var result = strategy().dispatch(execution(data), TIMEOUT);
        assertThat(result.status()).isEqualTo(RuntimeExecutionStrategy.DispatchStatus.RETRY_BEFORE_SIDE_EFFECT);
        assertThat(result.executionId()).isNull();
    }

    @Test
    void mapsDefiniteGatewayRejectionWithoutLeakingTheGatewayException() {
        RuntimeExecutionRequest data = dispatchData();
        when(journal.claimsRuntime(data.runtimeId())).thenReturn(false);
        when(gateway.submit(data, TIMEOUT)).thenThrow(new RuntimeRunGateway.SubmitRejectedException());

        RuntimeExecutionStrategy.DispatchOutcome outcome = strategy().dispatch(execution(data), TIMEOUT);

        assertThat(outcome.status())
                .isEqualTo(RuntimeExecutionStrategy.DispatchStatus.REJECTED_BEFORE_ACCEPTANCE);
        assertThat(outcome.executionId()).isNull();
    }

    @Test
    void mapsJournalAcceptanceToTheSameOpaqueIdentityContract() {
        RuntimeExecutionRequest data = dispatchDataWithBinding();
        String executionId = "pi-exec/" + UUID.randomUUID();
        when(journal.claimsRuntime(data.runtimeId())).thenReturn(true);
        when(journal.dispatch(data)).thenReturn(
                new RuntimeExecutionPort.DispatchResult(executionId, RuntimeExecutionPort.DispatchDisposition.ACCEPTED));

        RuntimeExecutionStrategy.DispatchOutcome outcome = strategy().dispatch(execution(data), TIMEOUT);

        assertThat(outcome.status()).isEqualTo(RuntimeExecutionStrategy.DispatchStatus.ACCEPTED);
        assertThat(outcome.executionId()).isEqualTo(executionId);
        verify(gateway, never()).submit(data, TIMEOUT);
    }

    @Test
    void selectsTheSingleClaimingExecutorFromMultipleProviderAdapters() {
        RuntimeExecutionRequest data = dispatchDataWithBinding();
        RuntimeExecutionPort legacy = mock(RuntimeExecutionPort.class);
        RuntimeExecutionPort pi = mock(RuntimeExecutionPort.class);
        when(legacy.claimsRuntime(data.runtimeId())).thenReturn(false);
        when(pi.claimsRuntime(data.runtimeId())).thenReturn(true);
        when(pi.dispatch(data)).thenReturn(new RuntimeExecutionPort.DispatchResult(
                "pi-exec/1", RuntimeExecutionPort.DispatchDisposition.ACCEPTED));
        var strategy = new RoutingRuntimeExecutionStrategy(gateway, List.of(legacy, pi));

        RuntimeExecutionStrategy.DispatchOutcome outcome = strategy.dispatch(data, TIMEOUT);

        assertThat(outcome.status()).isEqualTo(RuntimeExecutionStrategy.DispatchStatus.ACCEPTED);
        assertThat(outcome.executionId()).isEqualTo("pi-exec/1");
        verify(legacy, never()).dispatch(data);
        verify(pi).dispatch(data);
        verify(gateway, never()).submit(data, TIMEOUT);
    }

    @Test
    void failsClosedWhenMultipleProviderAdaptersClaimTheSameRuntime() {
        RuntimeExecutionRequest data = dispatchDataWithBinding();
        RuntimeExecutionPort first = mock(RuntimeExecutionPort.class);
        RuntimeExecutionPort second = mock(RuntimeExecutionPort.class);
        when(first.claimsRuntime(data.runtimeId())).thenReturn(true);
        when(second.claimsRuntime(data.runtimeId())).thenReturn(true);
        var strategy = new RoutingRuntimeExecutionStrategy(gateway, List.of(first, second));

        assertThatThrownBy(() -> strategy.dispatch(data, TIMEOUT))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("multiple runtime executors claim the persisted runtime binding");
        verify(first, never()).dispatch(data);
        verify(second, never()).dispatch(data);
        verify(gateway, never()).submit(data, TIMEOUT);
    }

    @Test
    void keepsRetryBeforeSideEffectDistinctFromRecoveryOwnership() {
        RuntimeExecutionRequest data = dispatchDataWithBinding();
        when(journal.claimsRuntime(data.runtimeId())).thenReturn(true);
        when(journal.dispatch(data)).thenReturn(
                new RuntimeExecutionPort.DispatchResult(null, RuntimeExecutionPort.DispatchDisposition.RETRY_BEFORE_SIDE_EFFECT));

        RuntimeExecutionStrategy.DispatchOutcome outcome = strategy().dispatch(execution(data), TIMEOUT);

        assertThat(outcome.status())
                .isEqualTo(RuntimeExecutionStrategy.DispatchStatus.RETRY_BEFORE_SIDE_EFFECT);
        assertThat(outcome.executionId()).isNull();
    }

    @ParameterizedTest(name = "dispatch result {index} is rejected as malformed")
    @MethodSource("malformedDispatchResults")
    void failsClosedForInvalidJournalDispatchOutcomes(RuntimeExecutionPort.DispatchResult result,
                                                       String messageFragment) {
        RuntimeExecutionRequest data = dispatchDataWithBinding();
        when(journal.claimsRuntime(data.runtimeId())).thenReturn(true);
        when(journal.dispatch(data)).thenReturn(result);

        assertThatThrownBy(() -> strategy().dispatch(execution(data), TIMEOUT))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(messageFragment);
        verify(gateway, never()).submit(data, TIMEOUT);
    }

    private static Stream<Arguments> malformedDispatchResults() {
        return Stream.of(
                Arguments.of((RuntimeExecutionPort.DispatchResult) null, "journal dispatch returned no outcome"));
    }

    @ParameterizedTest(name = "invalid dispatch result state {index} fails closed")
    @MethodSource("invalidDispatchResultStates")
    void rejectsInvalidDispatchResultStates(String executionId,
                                             RuntimeExecutionPort.DispatchDisposition disposition,
                                             String messageFragment) {
        assertThatThrownBy(() -> new RuntimeExecutionPort.DispatchResult(executionId, disposition))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(messageFragment);
    }

    private static Stream<Arguments> invalidDispatchResultStates() {
        return Stream.of(
                Arguments.of("pi-exec/1", null, "dispatch disposition is required"),
                Arguments.of(null, RuntimeExecutionPort.DispatchDisposition.ACCEPTED,
                        "requires an execution identity"),
                Arguments.of(null, RuntimeExecutionPort.DispatchDisposition.RECOVERY_OWNED,
                        "requires an execution identity"),
                Arguments.of("pi-exec/1", RuntimeExecutionPort.DispatchDisposition.REJECTED_BEFORE_ACCEPTANCE,
                        "must not carry an execution identity"),
                Arguments.of("pi-exec/1", RuntimeExecutionPort.DispatchDisposition.RETRY_BEFORE_SIDE_EFFECT,
                        "must not carry an execution identity"));
    }

    @Test
    void dispatchResultIdentityAndDispositionCannotBeOverriddenByProviderSubclasses() throws Exception {
        assertThat(Modifier.isFinal(RuntimeExecutionPort.DispatchResult.class
                .getDeclaredMethod("executionId").getModifiers())).isTrue();
        assertThat(Modifier.isFinal(RuntimeExecutionPort.DispatchResult.class
                .getDeclaredMethod("disposition").getModifiers())).isTrue();
    }

    @Test
    void mapsAnUnacceptedJournalMutationToRecoveryOwnership() {
        RuntimeExecutionRequest data = dispatchDataWithBinding();
        String executionId = "pi-exec/recovery-" + UUID.randomUUID();
        when(journal.claimsRuntime(data.runtimeId())).thenReturn(true);
        when(journal.dispatch(data)).thenReturn(
                new RuntimeExecutionPort.DispatchResult(executionId, RuntimeExecutionPort.DispatchDisposition.RECOVERY_OWNED));

        RuntimeExecutionStrategy.DispatchOutcome outcome = strategy().dispatch(execution(data), TIMEOUT);

        assertThat(outcome.status()).isEqualTo(RuntimeExecutionStrategy.DispatchStatus.RECOVERY_OWNED);
        assertThat(outcome.executionId()).isEqualTo(executionId);
    }

    @ParameterizedTest(name = "invalid opaque execution identity {index} fails closed")
    @MethodSource("invalidExecutionIdentities")
    void rejectsInvalidOpaqueExecutionIdentities(String executionId) {
        assertThatThrownBy(() -> new RuntimeExecutionPort.DispatchResult(executionId,
                RuntimeExecutionPort.DispatchDisposition.ACCEPTED))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("bounded printable");
    }

    @Test
    void acceptsTheMaximumLengthPrintableExecutionIdentityAtEveryCoreBoundary() {
        String executionId = "x".repeat(255);
        assertThat(new RuntimeRunGateway.Accepted(executionId).executionId()).isEqualTo(executionId);
        assertThat(new RuntimeExecutionPort.DispatchResult(executionId,
                RuntimeExecutionPort.DispatchDisposition.ACCEPTED).executionId())
                .isEqualTo(executionId);
        RuntimeExecutionRequest data = dispatchData();
        assertThat(new RuntimeExecutionRequest(
                data.runId(), data.deploymentRevisionId(), data.agentVersionId(), data.runtimeId(), data.inputJson(),
                data.runtimeEndpoint(), data.artifactUri(), data.artifactDigest(), data.manifestJson(),
                data.configurationJson(), data.runStateVersion(), data.fencingToken(), executionId,
                RuntimeBindingAuthority.GATEWAY)
                .existingExecutionId()).isEqualTo(executionId);
        assertThat(new RuntimeExecutionStrategy.DispatchOutcome(
                RuntimeExecutionStrategy.DispatchStatus.ACCEPTED, executionId).executionId())
                .isEqualTo(executionId);
    }

    @ParameterizedTest
    @MethodSource("invalidExecutionIdentities")
    void gatewayAcceptanceRejectsInvalidOpaqueExecutionIdentities(String executionId) {
        assertThatThrownBy(() -> new RuntimeRunGateway.Accepted(executionId))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("bounded printable");
    }

    @ParameterizedTest
    @MethodSource("invalidExecutionIdentities")
    void runtimeRequestRejectsInvalidExistingExecutionIdentities(String executionId) {
        RuntimeExecutionRequest data = dispatchData();
        assertThatThrownBy(() -> new RuntimeExecutionRequest(
                data.runId(), data.deploymentRevisionId(), data.agentVersionId(), data.runtimeId(), data.inputJson(),
                data.runtimeEndpoint(), data.artifactUri(), data.artifactDigest(), data.manifestJson(),
                data.configurationJson(), data.runStateVersion(), data.fencingToken(), executionId,
                RuntimeBindingAuthority.GATEWAY))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("bounded printable");
    }

    private static Stream<Arguments> invalidExecutionIdentities() {
        return Stream.of(
                Arguments.of(" "),
                Arguments.of("x".repeat(256)),
                Arguments.of("pi-exec/forged\nidentity"),
                Arguments.of("nul\u0000identity"),
                Arguments.of("del\u007fidentity"),
                Arguments.of("c1\u0085identity"));
    }

    @Test
    void delegatesGatewayCancellationWithTheOriginalControlValues() {
        RuntimeExecutionRequest data = dispatchData();
        when(journal.claimsRuntime(data.runtimeId())).thenReturn(false);

        RuntimeExecutionStrategy.CancelOutcome outcome = strategy()
                .cancel(cancellation(data, "operator request"), TIMEOUT);

        assertThat(outcome.status()).isEqualTo(RuntimeExecutionStrategy.CancelStatus.DELIVERED);
        verify(gateway).cancel(data, NOW, "operator request", TIMEOUT);
        verify(journal, never()).cancel(any(RuntimeCancellationRequest.class));
    }

    @Test
    void mapsAllJournalCancellationOutcomesWithoutProviderVocabulary() {
        RuntimeExecutionRequest data = dispatchDataWithBinding();
        when(journal.claimsRuntime(data.runtimeId())).thenReturn(true);
        when(journal.cancel(cancellation(data, "one")))
                .thenReturn(cancelResult(RuntimeExecutionPort.CancelDisposition.RETRY_BEFORE_SIDE_EFFECT));
        when(journal.cancel(cancellation(data, "two")))
                .thenReturn(cancelResult(RuntimeExecutionPort.CancelDisposition.CANCELLED_BEFORE_EXECUTION));
        when(journal.cancel(cancellation(data, "three")))
                .thenReturn(cancelResult(RuntimeExecutionPort.CancelDisposition.RECOVERY_OWNED));
        when(journal.cancel(cancellation(data, "four")))
                .thenReturn(cancelResult(RuntimeExecutionPort.CancelDisposition.DELIVERED));
        var strategy = strategy();

        assertThat(strategy.cancel(cancellation(data, "one"), TIMEOUT).status())
                .isEqualTo(RuntimeExecutionStrategy.CancelStatus.RETRY_BEFORE_SIDE_EFFECT);
        assertThat(strategy.cancel(cancellation(data, "two"), TIMEOUT).status())
                .isEqualTo(RuntimeExecutionStrategy.CancelStatus.CANCELLED_BEFORE_EXECUTION);
        assertThat(strategy.cancel(cancellation(data, "three"), TIMEOUT).status())
                .isEqualTo(RuntimeExecutionStrategy.CancelStatus.RECOVERY_OWNED);
        assertThat(strategy.cancel(cancellation(data, "four"), TIMEOUT).status())
                .isEqualTo(RuntimeExecutionStrategy.CancelStatus.DELIVERED);
        verify(gateway, never()).cancel(data, NOW, "one", TIMEOUT);
    }

    @Test
    void preservesTheCompleteNeutralCancellationRequestThroughJournalRouting() {
        RuntimeExecutionRequest data = dispatchDataWithBinding();
        RuntimeCancellationRequest request = cancellation(data, "operator reason retained");
        when(journal.claimsRuntime(data.runtimeId())).thenReturn(true);
        when(journal.cancel(request)).thenReturn(
                cancelResult(RuntimeExecutionPort.CancelDisposition.DELIVERED));

        assertThat(strategy().cancel(request, TIMEOUT).status())
                .isEqualTo(RuntimeExecutionStrategy.CancelStatus.DELIVERED);

        verify(journal).cancel(request);
    }

    @Test
    void failsClosedWhenJournalCancellationReturnsNoOutcome() {
        RuntimeExecutionRequest data = dispatchDataWithBinding();
        when(journal.claimsRuntime(data.runtimeId())).thenReturn(true);
        when(journal.cancel(cancellation(data, "operator"))).thenReturn(null);

        assertThatThrownBy(() -> strategy().cancel(cancellation(data, "operator"), TIMEOUT))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no outcome");
        verify(gateway, never()).cancel(data, NOW, "operator", TIMEOUT);
    }

    @Test
    void cancellationResultRequiresAClosedDisposition() {
        assertThatThrownBy(() -> new RuntimeExecutionPort.CancelResult(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("disposition");
    }

    @Test
    void rejectsAcceptedOutcomeWithoutAnExecutionIdentity() {
        assertThatThrownBy(() -> new RuntimeExecutionStrategy.DispatchOutcome(
                RuntimeExecutionStrategy.DispatchStatus.ACCEPTED, " "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("identity");
    }

    @Test
    void rejectsRecoveryOwnershipWithoutAnExecutionIdentity() {
        assertThatThrownBy(() -> new RuntimeExecutionStrategy.DispatchOutcome(
                RuntimeExecutionStrategy.DispatchStatus.RECOVERY_OWNED, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("identity");
    }

    @Test
    void rejectsPreAcceptanceOutcomeWithAnExecutionIdentity() {
        assertThatThrownBy(() -> new RuntimeExecutionStrategy.DispatchOutcome(
                RuntimeExecutionStrategy.DispatchStatus.REJECTED_BEFORE_ACCEPTANCE, "unexpected"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not");
        assertThatThrownBy(() -> new RuntimeExecutionStrategy.DispatchOutcome(
                RuntimeExecutionStrategy.DispatchStatus.RETRY_BEFORE_SIDE_EFFECT, "unexpected"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not");
    }

    @Test
    void rejectsUnboundedOrControlCharacterExecutionIdentities() {
        assertThatThrownBy(() -> new RuntimeExecutionStrategy.DispatchOutcome(
                RuntimeExecutionStrategy.DispatchStatus.ACCEPTED, "x".repeat(256)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("bounded printable");
        assertThatThrownBy(() -> new RuntimeExecutionStrategy.DispatchOutcome(
                RuntimeExecutionStrategy.DispatchStatus.ACCEPTED, "session\nforged"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("bounded printable");
        for (String control : new String[] {"session\u0000forged", "session\u007fforged", "session\u0085forged"}) {
            assertThatThrownBy(() -> new RuntimeExecutionStrategy.DispatchOutcome(
                    RuntimeExecutionStrategy.DispatchStatus.ACCEPTED, control))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("bounded printable");
        }
    }

    @Test
    void failsClosedWhenPersistedJournalRoutingExistsButTheExecutorIsDisabled() {
        RuntimeExecutionRequest data = dispatchDataWithBinding();
        var strategy = new RoutingRuntimeExecutionStrategy(gateway, Optional.empty());

        assertThatThrownBy(() -> strategy.dispatch(execution(data), TIMEOUT))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("journal runtime execution is disabled");
        verify(gateway, never()).submit(data, TIMEOUT);
    }

    @Test
    void failsClosedWhenPersistedBindingDoesNotMatchTheConfiguredExecutor() {
        RuntimeExecutionRequest data = dispatchDataWithBinding();
        when(journal.claimsRuntime(data.runtimeId())).thenReturn(false);

        assertThatThrownBy(() -> strategy().dispatch(execution(data), TIMEOUT))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("persisted runtime binding does not match the configured executor");
        assertThatThrownBy(() -> strategy().cancel(cancellation(data, "operator reason"), TIMEOUT))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("persisted runtime binding does not match the configured executor");
        verify(journal, never()).dispatch(data);
        verify(journal, never()).cancel(any(RuntimeCancellationRequest.class));
        verify(gateway, never()).submit(data, TIMEOUT);
        verify(gateway, never()).cancel(data, NOW, "operator reason", TIMEOUT);
    }

    @Test
    void failsClosedWhenAClaimedJournalRuntimeHasNoPersistedBinding() {
        RuntimeExecutionRequest data = dispatchData();
        when(journal.claimsRuntime(data.runtimeId())).thenReturn(true);

        assertThatThrownBy(() -> strategy().dispatch(execution(data), TIMEOUT))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("journal runtime deployment binding is unavailable");
        assertThatThrownBy(() -> strategy().cancel(cancellation(data, "operator"), TIMEOUT))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("journal runtime deployment binding is unavailable");
        verify(journal, never()).dispatch(data);
        verify(journal, never()).cancel(any(RuntimeCancellationRequest.class));
        verify(gateway, never()).submit(data, TIMEOUT);
        verify(gateway, never()).cancel(data, NOW, "operator", TIMEOUT);
    }

    private RoutingRuntimeExecutionStrategy strategy() {
        return new RoutingRuntimeExecutionStrategy(gateway, Optional.of(journal));
    }

    private RuntimeExecutionRequest execution(RuntimeExecutionRequest data) {
        return data;
    }

    private RuntimeCancellationRequest cancellation(RuntimeExecutionRequest data, String reason) {
        return new RuntimeCancellationRequest(execution(data), NOW, reason);
    }

    private static RuntimeExecutionPort.CancelResult cancelResult(
            RuntimeExecutionPort.CancelDisposition disposition) {
        return new RuntimeExecutionPort.CancelResult(disposition);
    }

    private static RuntimeExecutionRequest dispatchData() {
        Run run = new Run(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "{}", NOW);
        return new RuntimeExecutionRequest(run.id(), run.deploymentRevisionId(), run.agentVersionId(),
                run.runtimeId(), run.inputJson(), "https://runtime.example", "file:///artifact", "digest",
                "{}", "{}", run.stateVersion(), 1, run.sessionId(), RuntimeBindingAuthority.GATEWAY);
    }

    private static RuntimeExecutionRequest dispatchDataWithBinding() {
        RuntimeExecutionRequest base = dispatchData();
        return new RuntimeExecutionRequest(base.runId(), base.deploymentRevisionId(), base.agentVersionId(),
                base.runtimeId(), base.inputJson(), base.runtimeEndpoint(), base.artifactUri(),
                base.artifactDigest(), base.manifestJson(), base.configurationJson(), base.runStateVersion(),
                base.fencingToken(), base.existingExecutionId(), RuntimeBindingAuthority.DURABLE_EXECUTION_PORT);
    }

}
