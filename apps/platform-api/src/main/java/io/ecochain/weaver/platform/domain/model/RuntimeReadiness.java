package io.ecochain.weaver.platform.domain.model;

import java.time.Instant;
import java.util.UUID;

/** Provider-neutral, durable evidence for a Runtime readiness verification. */
public final class RuntimeReadiness {
    private static final String DIGEST = "sha256:[a-f0-9]{64}";
    private static final String IDENTITY = "[A-Za-z0-9][A-Za-z0-9._:@/-]{0,127}";

    private RuntimeReadiness() {}

    public enum Phase { LIVE_ACTIVATION, RESTART }
    public enum Outcome { READY, REJECTED, UNKNOWN }

    public record Challenge(UUID id, UUID runtimeId, UUID jobId, Phase phase,
                            String runtimeInstanceId, String runtimeReleaseDigest, String compositionSetDigest,
                            String bindingSetDigest, UUID incarnationId, String configDigest,
                            long fencingToken, String challengeDigest, Instant challengedAt) {
        public Challenge {
            if (id == null || runtimeId == null || jobId == null || phase == null
                    || incarnationId == null || challengedAt == null || !validIdentity(runtimeInstanceId)
                    || !validDigest(runtimeReleaseDigest) || !validDigest(compositionSetDigest)
                    || !validDigest(bindingSetDigest) || !validDigest(configDigest)
                    || !validDigest(challengeDigest) || fencingToken < 0
                    || (phase == Phase.RESTART && fencingToken < 1)) {
                throw new IllegalArgumentException("invalid-runtime-readiness-challenge");
            }
            String expected = RuntimeReadinessDigests.challenge(id, runtimeId, jobId, phase,
                    runtimeInstanceId, runtimeReleaseDigest, compositionSetDigest, bindingSetDigest,
                    incarnationId, configDigest, fencingToken, challengedAt);
            if (!expected.equals(challengeDigest)) {
                throw new IllegalArgumentException("invalid-runtime-readiness-challenge-digest");
            }
        }
    }

    public record Receipt(String schemaVersion, Challenge challenge, Outcome outcome, String reasonCode,
                          String evidenceDigest, String receiptDigest, Instant decidedAt) {
        public Receipt {
            if (!"weaver.runtime-readiness-receipt.v1".equals(schemaVersion)
                    || challenge == null || outcome == null
                    || reasonCode == null || !reasonCode.matches("[a-z][a-z0-9-]{0,63}")
                    || evidenceDigest == null || !validDigest(evidenceDigest)
                    || receiptDigest == null || !validDigest(receiptDigest)
                    || (outcome == Outcome.UNKNOWN) != (decidedAt == null)) {
                throw new IllegalArgumentException("invalid-runtime-readiness-receipt");
            }
            String expected = RuntimeReadinessDigests.receipt(challenge.challengeDigest(), outcome,
                    reasonCode, evidenceDigest);
            if (!expected.equals(receiptDigest)) {
                throw new IllegalArgumentException("invalid-runtime-readiness-receipt-digest");
            }
        }
    }

    private static boolean validDigest(String value) {
        return value != null && value.matches(DIGEST);
    }

    private static boolean validIdentity(String value) {
        return value != null && value.matches(IDENTITY);
    }
}
