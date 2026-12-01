package io.ecochain.weaver.platform.infrastructure.runtime.pi;

import io.ecochain.weaver.platform.domain.model.RuntimeReadiness;
import io.ecochain.weaver.platform.domain.model.RuntimeReadinessDigests;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * Host-owned verification of the existing durable RuntimeReadiness receipt.
 *
 * <p>This is intentionally not a second readiness protocol: the receipt is
 * the one produced by {@code RuntimeReadinessService}.  A provider may claim
 * a runtime only while that receipt is conclusive, bound to the requested
 * runtime, and within the caller-supplied freshness window.</p>
 */
final class PiRuntimeReadinessAttestation {
    private PiRuntimeReadinessAttestation() {}

    static boolean isFreshReady(RuntimeReadiness.Receipt receipt, ReceiptReference reference,
                                RuntimeReadiness.Challenge expectedChallenge, UUID runtimeId,
                                Clock clock, Duration maxAge) {
        if (receipt == null || reference == null || expectedChallenge == null || runtimeId == null || clock == null || maxAge == null
                || maxAge.isNegative() || maxAge.isZero()) return false;
        try {
            if (receipt.outcome() != RuntimeReadiness.Outcome.READY
                    || !runtimeId.equals(receipt.challenge().runtimeId())
                    // Runtime id alone is not an incarnation fence.  Require the complete
                    // durable challenge tuple (release, composition, bindings, config,
                    // incarnation, fencing token and phase) to be the currently admitted one.
                    || !expectedChallenge.equals(receipt.challenge())
                    || !RuntimeReadinessDigests.RECEIPT_SCHEMA.equals(reference.schemaVersion())
                    || !receipt.challenge().challengeDigest().equals(reference.challengeDigest())
                    || !receipt.receiptDigest().equals(reference.receiptDigest())) return false;
            Instant now = clock.instant();
            Instant decided = receipt.decidedAt();
            Instant challenged = receipt.challenge().challengedAt();
            if (decided == null || challenged == null || decided.isAfter(now)
                    || challenged.isAfter(now)) return false;
            return decided.plus(maxAge).isAfter(now);
        } catch (RuntimeException invalidReceipt) {
            // Readiness is an admission boundary.  Malformed or hostile
            // evidence must never make a runtime routable.
            return false;
        }
    }

    /** Exact opaque tuple returned by RuntimeHttpSurface /health. */
    record ReceiptReference(String schemaVersion, String challengeDigest, String receiptDigest) {}
}
