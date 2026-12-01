package io.ecochain.weaver.platform.application.runtime;

import io.ecochain.weaver.platform.domain.model.RuntimeReadiness;
import io.ecochain.weaver.platform.domain.model.RuntimeReadiness.*;
import io.ecochain.weaver.platform.domain.model.RuntimeReadinessDigests;
import io.ecochain.weaver.platform.domain.repository.RuntimeReadinessRepository;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

class RuntimeReadinessServiceTest {
    private static final String DIGEST = "sha256:" + "a".repeat(64);
    private static final UUID CHALLENGE = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private final FakeRepository repository = new FakeRepository();
    private final RuntimeReadinessService service = new RuntimeReadinessService(repository, () -> CHALLENGE,
            Clock.fixed(Instant.parse("2026-09-24T00:00:00Z"), ZoneOffset.UTC));

    @Test void persistsChallengeBeforeVerifierAndStoresReadyEvidence() {
        var receipt = service.verify(request(Phase.LIVE_ACTIVATION, 0), challenge -> {
            assertThat(repository.reserved).isTrue();
            return new RuntimeReadinessVerifier.Verification(Outcome.READY, "host-ready", DIGEST);
        });
        assertThat(receipt.outcome()).isEqualTo(Outcome.READY);
        assertThat(receipt.reasonCode()).isEqualTo("host-ready");
        assertThat(receipt.evidenceDigest()).isEqualTo(DIGEST);
    }

    @Test void rejectedAndRestartAreDurableWithoutProviderNames() {
        var receipt = service.verify(request(Phase.RESTART, 7), challenge ->
                new RuntimeReadinessVerifier.Verification(Outcome.REJECTED, "binding-mismatch", DIGEST));
        assertThat(receipt.outcome()).isEqualTo(Outcome.REJECTED);
        assertThat(receipt.challenge().phase()).isEqualTo(Phase.RESTART);
        assertThat(receipt.challenge().fencingToken()).isEqualTo(7);
    }

    @Test void verifierFailureBecomesSanitizedUnknownAndReplayDoesNotVerifyAgain() {
        int[] calls = {0};
        var verifier = (RuntimeReadinessVerifier) challenge -> { calls[0]++; throw new RuntimeException("secret-provider-token"); };
        var first = service.verify(request(Phase.LIVE_ACTIVATION, 0), verifier);
        var second = service.verify(request(Phase.LIVE_ACTIVATION, 0), verifier);
        assertThat(first.outcome()).isEqualTo(Outcome.UNKNOWN);
        assertThat(first.reasonCode()).isEqualTo("verification-uncertain");
        assertThat(first.reasonCode()).doesNotContain("secret");
        assertThat(second).isEqualTo(first);
        assertThat(calls[0]).isOne();
    }

    @Test void canonicalizesChallengeTimestampToPostgresMicroseconds() {
        var precise = new RuntimeReadinessService(repository, () -> CHALLENGE,
                Clock.fixed(Instant.parse("2026-09-24T00:00:00.123456789Z"), ZoneOffset.UTC));

        precise.verify(request(Phase.LIVE_ACTIVATION, 0), challenge ->
                new RuntimeReadinessVerifier.Verification(Outcome.READY, "host-ready", DIGEST));

        assertThat(repository.stored.challenge().challengedAt())
                .isEqualTo(Instant.parse("2026-09-24T00:00:00.123456Z"));
    }

    private static RuntimeReadinessService.Request request(Phase phase, long fence) {
        return new RuntimeReadinessService.Request(UUID.randomUUID(), UUID.randomUUID(), phase, DIGEST,
                "runtime-instance-1", DIGEST, DIGEST, UUID.randomUUID(), DIGEST, fence);
    }

    private static final class FakeRepository implements RuntimeReadinessRepository {
        private Receipt stored;
        private boolean reserved;
        @Override public Reservation reserve(Challenge challenge) {
            if (stored != null) return new Reservation(false, stored);
            reserved = true;
            String receiptDigest = RuntimeReadinessDigests.receipt(challenge.challengeDigest(), Outcome.UNKNOWN,
                    "verification-pending", DIGEST);
            stored = new Receipt("weaver.runtime-readiness-receipt.v1", challenge, Outcome.UNKNOWN,
                    "verification-pending", DIGEST, receiptDigest, null);
            return new Reservation(true, stored);
        }
        @Override public Receipt decide(UUID id, String digest, Outcome outcome, String reason, String evidence, Instant at) {
            stored = new Receipt("weaver.runtime-readiness-receipt.v1", stored.challenge(), outcome, reason, evidence,
                    RuntimeReadinessDigests.receipt(digest, outcome, reason, evidence), at);
            return stored;
        }
        @Override public Receipt decideUnknown(UUID id, String digest, String reason, String evidence, Instant ignored) {
            stored = new Receipt("weaver.runtime-readiness-receipt.v1", stored.challenge(), Outcome.UNKNOWN, reason, evidence,
                    RuntimeReadinessDigests.receipt(digest, Outcome.UNKNOWN, reason, evidence), null);
            return stored;
        }
        @Override public Optional<Receipt> find(UUID id) { return Optional.ofNullable(stored); }
    }
}
