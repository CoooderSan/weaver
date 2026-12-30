package io.ecochain.weaver.platform.infrastructure.runtime.pi;

import io.ecochain.weaver.platform.application.runtime.RuntimeBindingAuthority;
import io.ecochain.weaver.platform.application.runtime.RuntimeCancellationRequest;
import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionPort;
import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionRequest;
import io.ecochain.weaver.platform.application.runtime.RuntimeRunGateway;
import io.ecochain.weaver.platform.domain.model.RuntimeReadiness;
import io.ecochain.weaver.platform.domain.model.RuntimeReadinessDigests;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PiRuntimeGatewayProviderTest {
    private static final Duration DISPATCH_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration CANCEL_TIMEOUT = Duration.ofSeconds(2);
    private static final Instant NOW = Instant.parse("2026-09-29T00:10:00Z");
    private final UUID runtimeId = UUID.randomUUID();
    private final RuntimeRunGateway gateway = mock(RuntimeRunGateway.class);

    @Test
    void bridgesAcceptedDispatchAndCancellationThroughTheNeutralGateway() {
        RuntimeExecutionRequest execution = request();
        RuntimeCancellationRequest cancellation = new RuntimeCancellationRequest(
                execution, Instant.parse("2026-09-29T00:00:00Z"), "operator");
        when(gateway.submit(execution, DISPATCH_TIMEOUT))
                .thenReturn(new RuntimeRunGateway.Accepted("pi-execution-1"));
        PiRuntimeExecutionPort port = port(true);

        assertThat(port.dispatch(execution).executionId()).isEqualTo("pi-execution-1");
        assertThat(port.dispatch(execution).disposition())
                .isEqualTo(RuntimeExecutionPort.DispatchDisposition.ACCEPTED);
        assertThat(port.cancel(cancellation).disposition())
                .isEqualTo(RuntimeExecutionPort.CancelDisposition.DELIVERED);
        verify(gateway).cancel(execution, cancellation.requestedAt(), cancellation.reason(), CANCEL_TIMEOUT);
    }

    @Test
    void translatesOnlyDefinitePreAcceptanceRejectionIntoSafeRetry() {
        RuntimeExecutionRequest execution = request();
        when(gateway.submit(execution, DISPATCH_TIMEOUT))
                .thenThrow(new RuntimeRunGateway.SubmitRejectedException());

        RuntimeExecutionPort.DispatchResult result = port(true).dispatch(execution);

        assertThat(result.disposition()).isEqualTo(RuntimeExecutionPort.DispatchDisposition.RETRY_BEFORE_SIDE_EFFECT);
        assertThat(result.executionId()).isNull();
    }

    @Test
    void translatesExplicitNotAcceptedIntoSafeRetry() {
        RuntimeExecutionRequest execution = request();
        when(gateway.submit(execution, DISPATCH_TIMEOUT)).thenThrow(new RuntimeRunGateway.SubmitNotAcceptedException());
        assertThat(port(true).dispatch(execution).disposition())
                .isEqualTo(RuntimeExecutionPort.DispatchDisposition.RETRY_BEFORE_SIDE_EFFECT);
    }

    @Test
    void propagatesAmbiguousTransportFailureAndReadinessRemainsFailClosed() {
        RuntimeExecutionRequest execution = request();
        when(gateway.submit(execution, DISPATCH_TIMEOUT)).thenThrow(new IllegalStateException("transport unknown"));

        assertThat(port(false).claimsRuntime(runtimeId)).isFalse();
        assertThatThrownBy(() -> port(true).dispatch(execution))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("transport unknown");
    }

    @Test
    void failsClosedWhenTheHostReceiptObservationIsUnavailableOrMismatched() {
        RuntimeReadiness.Receipt receipt = receipt(RuntimeReadiness.Outcome.READY);
        var mismatch = new PiRuntimeReadinessAttestation.ReceiptReference(
                RuntimeReadinessDigests.RECEIPT_SCHEMA,
                receipt.challenge().challengeDigest(), RuntimeReadinessDigests.sha256("forged-receipt"));
        var mismatched = new PiRuntimeExecutionPort(PiRuntimeGatewayProvider.hostRegistration(
                runtimeId::equals, gateway, () -> receipt, receipt::challenge, () -> mismatch, runtimeId,
                Clock.fixed(NOW, ZoneOffset.UTC), Duration.ofMinutes(1),
                DISPATCH_TIMEOUT, CANCEL_TIMEOUT));
        var unavailable = new PiRuntimeExecutionPort(PiRuntimeGatewayProvider.hostRegistration(
                runtimeId::equals, gateway, () -> receipt, receipt::challenge, () -> { throw new IllegalStateException("host unavailable"); }, runtimeId,
                Clock.fixed(NOW, ZoneOffset.UTC), Duration.ofMinutes(1),
                DISPATCH_TIMEOUT, CANCEL_TIMEOUT));

        assertThat(mismatched.claimsRuntime(runtimeId)).isFalse();
        assertThat(unavailable.claimsRuntime(runtimeId)).isFalse();
    }

    @Test
    void rejectsAReplayFromAnEarlierIncarnationEvenWhenItsReceiptIsFreshAndObserved() {
        RuntimeReadiness.Receipt oldReceipt = receipt(RuntimeReadiness.Outcome.READY);
        RuntimeReadiness.Receipt currentReceipt = receipt(RuntimeReadiness.Outcome.READY);
        var oldReference = new PiRuntimeReadinessAttestation.ReceiptReference(
                RuntimeReadinessDigests.RECEIPT_SCHEMA,
                oldReceipt.challenge().challengeDigest(), oldReceipt.receiptDigest());
        var replayed = new PiRuntimeExecutionPort(PiRuntimeGatewayProvider.hostRegistration(
                runtimeId::equals, gateway, () -> oldReceipt, currentReceipt::challenge,
                () -> oldReference, runtimeId, Clock.fixed(NOW, ZoneOffset.UTC),
                Duration.ofMinutes(1), DISPATCH_TIMEOUT, CANCEL_TIMEOUT));

        assertThat(replayed.claimsRuntime(runtimeId)).isFalse();
    }

    private PiRuntimeExecutionPort port(boolean ready) {
        RuntimeReadiness.Receipt receipt = receipt(ready ? RuntimeReadiness.Outcome.READY : RuntimeReadiness.Outcome.REJECTED);
        var reference = new PiRuntimeReadinessAttestation.ReceiptReference(
                RuntimeReadinessDigests.RECEIPT_SCHEMA,
                receipt.challenge().challengeDigest(), receipt.receiptDigest());
        return new PiRuntimeExecutionPort(PiRuntimeGatewayProvider.hostRegistration(
                runtimeId::equals, gateway, () -> receipt, receipt::challenge, () -> reference, runtimeId,
                Clock.fixed(NOW, ZoneOffset.UTC), Duration.ofMinutes(1),
                DISPATCH_TIMEOUT, CANCEL_TIMEOUT));
    }

    private RuntimeReadiness.Receipt receipt(RuntimeReadiness.Outcome outcome) {
        UUID challengeId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        UUID incarnation = UUID.randomUUID();
        Instant challengedAt = NOW.minusSeconds(10);
        String release = RuntimeReadinessDigests.sha256("release");
        String composition = RuntimeReadinessDigests.sha256("composition");
        String bindings = RuntimeReadinessDigests.sha256("bindings");
        String config = RuntimeReadinessDigests.sha256("config");
        String challengeDigest = RuntimeReadinessDigests.challenge(challengeId, runtimeId, jobId,
                RuntimeReadiness.Phase.LIVE_ACTIVATION, "instance", release, composition, bindings,
                incarnation, config, 0, challengedAt);
        var challenge = new RuntimeReadiness.Challenge(challengeId, runtimeId, jobId,
                RuntimeReadiness.Phase.LIVE_ACTIVATION, "instance", release, composition, bindings,
                incarnation, config, 0, challengeDigest, challengedAt);
        String reason = outcome == RuntimeReadiness.Outcome.READY ? "host-ready" : "host-rejected";
        String evidence = RuntimeReadinessDigests.sha256(reason);
        String receiptDigest = RuntimeReadinessDigests.receipt(challengeDigest, outcome, reason, evidence);
        return new RuntimeReadiness.Receipt(RuntimeReadinessDigests.RECEIPT_SCHEMA, challenge,
                outcome, reason, evidence, receiptDigest, NOW.minusSeconds(5));
    }

    private RuntimeExecutionRequest request() {
        return new RuntimeExecutionRequest(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), runtimeId,
                "{}", "pi://host", "file:///artifact", "sha256:digest", "{}", "{}", 0, 1, null,
                RuntimeBindingAuthority.DURABLE_EXECUTION_PORT);
    }
}
