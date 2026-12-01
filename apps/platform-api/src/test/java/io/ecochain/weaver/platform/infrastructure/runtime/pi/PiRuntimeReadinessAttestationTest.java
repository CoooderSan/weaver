package io.ecochain.weaver.platform.infrastructure.runtime.pi;

import io.ecochain.weaver.platform.domain.model.RuntimeReadiness;
import io.ecochain.weaver.platform.domain.model.RuntimeReadinessDigests;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class PiRuntimeReadinessAttestationTest {
    private static final Instant NOW = Instant.parse("2026-09-29T00:10:00Z");
    private final UUID runtimeId = UUID.randomUUID();
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

    @Test
    void acceptsOnlyFreshReadyReceiptBoundToRuntime() {
        RuntimeReadiness.Receipt receipt = receipt(runtimeId, NOW.minusSeconds(30), NOW.minusSeconds(5), RuntimeReadiness.Outcome.READY);

        assertThat(PiRuntimeReadinessAttestation.isFreshReady(receipt, reference(receipt), receipt.challenge(), runtimeId, clock, Duration.ofMinutes(1))).isTrue();
    }

    @Test
    void rejectsUnknownExpiredAndMismatchedReceipts() {
        RuntimeReadiness.Receipt unknown = receipt(runtimeId, NOW.minusSeconds(5), null, RuntimeReadiness.Outcome.UNKNOWN);
        RuntimeReadiness.Receipt expired = receipt(runtimeId, NOW.minusSeconds(120), NOW.minusSeconds(120), RuntimeReadiness.Outcome.READY);
        RuntimeReadiness.Receipt mismatch = receipt(UUID.randomUUID(), NOW.minusSeconds(5), NOW.minusSeconds(1), RuntimeReadiness.Outcome.READY);

        assertThat(PiRuntimeReadinessAttestation.isFreshReady(unknown, reference(unknown), unknown.challenge(), runtimeId, clock, Duration.ofMinutes(1))).isFalse();
        assertThat(PiRuntimeReadinessAttestation.isFreshReady(expired, reference(expired), expired.challenge(), runtimeId, clock, Duration.ofMinutes(1))).isFalse();
        assertThat(PiRuntimeReadinessAttestation.isFreshReady(mismatch, reference(mismatch), mismatch.challenge(), runtimeId, clock, Duration.ofMinutes(1))).isFalse();
    }

    @Test
    void rejectsInvalidFreshnessConfigurationAndFutureEvidence() {
        RuntimeReadiness.Receipt future = receipt(runtimeId, NOW.plusSeconds(1), NOW.plusSeconds(1), RuntimeReadiness.Outcome.READY);
        RuntimeReadiness.Receipt exactExpiry = receipt(runtimeId, NOW.minusSeconds(60), NOW.minusSeconds(60), RuntimeReadiness.Outcome.READY);

        assertThat(PiRuntimeReadinessAttestation.isFreshReady(future, reference(future), future.challenge(), runtimeId, clock, Duration.ZERO)).isFalse();
        assertThat(PiRuntimeReadinessAttestation.isFreshReady(future, reference(future), future.challenge(), runtimeId, clock, Duration.ofMinutes(1))).isFalse();
        assertThat(PiRuntimeReadinessAttestation.isFreshReady(exactExpiry, reference(exactExpiry), exactExpiry.challenge(), runtimeId, clock, Duration.ofMinutes(1))).isFalse();
        assertThat(PiRuntimeReadinessAttestation.isFreshReady(null, null, null, runtimeId, clock, Duration.ofMinutes(1))).isFalse();
    }

    @Test
    void rejectsAHostObservationThatDoesNotMatchTheDurableReceipt() {
        RuntimeReadiness.Receipt receipt = receipt(runtimeId, NOW.minusSeconds(5), NOW.minusSeconds(1), RuntimeReadiness.Outcome.READY);
        var mismatch = new PiRuntimeReadinessAttestation.ReceiptReference(
                RuntimeReadinessDigests.RECEIPT_SCHEMA,
                RuntimeReadinessDigests.sha256("other-challenge"),
                receipt.receiptDigest());

        assertThat(PiRuntimeReadinessAttestation.isFreshReady(
                receipt, mismatch, receipt.challenge(), runtimeId, clock, Duration.ofMinutes(1))).isFalse();
    }

    @Test
    void rejectsAStillFreshReceiptFromAnEarlierRuntimeIncarnation() {
        RuntimeReadiness.Receipt oldReceipt = receipt(runtimeId, NOW.minusSeconds(10), NOW.minusSeconds(5), RuntimeReadiness.Outcome.READY);
        RuntimeReadiness.Receipt currentReceipt = receipt(runtimeId, NOW.minusSeconds(4), NOW.minusSeconds(1), RuntimeReadiness.Outcome.READY);

        assertThat(PiRuntimeReadinessAttestation.isFreshReady(
                oldReceipt, reference(oldReceipt), currentReceipt.challenge(), runtimeId, clock, Duration.ofMinutes(1))).isFalse();
    }

    private RuntimeReadiness.Receipt receipt(UUID boundRuntime, Instant challengedAt,
                                              Instant decidedAt, RuntimeReadiness.Outcome outcome) {
        UUID challengeId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        UUID incarnation = UUID.randomUUID();
        String release = RuntimeReadinessDigests.sha256("release");
        String composition = RuntimeReadinessDigests.sha256("composition");
        String bindings = RuntimeReadinessDigests.sha256("bindings");
        String config = RuntimeReadinessDigests.sha256("config");
        String challengeDigest = RuntimeReadinessDigests.challenge(challengeId, boundRuntime, jobId,
                RuntimeReadiness.Phase.LIVE_ACTIVATION, "instance", release, composition, bindings,
                incarnation, config, 0, challengedAt);
        var challenge = new RuntimeReadiness.Challenge(challengeId, boundRuntime, jobId,
                RuntimeReadiness.Phase.LIVE_ACTIVATION, "instance", release, composition, bindings,
                incarnation, config, 0, challengeDigest, challengedAt);
        String reason = outcome == RuntimeReadiness.Outcome.READY ? "host-ready" : "verification-uncertain";
        String evidence = RuntimeReadinessDigests.sha256(reason);
        String receiptDigest = RuntimeReadinessDigests.receipt(challengeDigest, outcome, reason, evidence);
        return new RuntimeReadiness.Receipt(RuntimeReadinessDigests.RECEIPT_SCHEMA, challenge,
                outcome, reason, evidence, receiptDigest, decidedAt);
    }

    private PiRuntimeReadinessAttestation.ReceiptReference reference(RuntimeReadiness.Receipt receipt) {
        return new PiRuntimeReadinessAttestation.ReceiptReference(RuntimeReadinessDigests.RECEIPT_SCHEMA,
                receipt.challenge().challengeDigest(), receipt.receiptDigest());
    }
}
