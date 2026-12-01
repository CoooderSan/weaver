package io.ecochain.weaver.platform.application.runtime;

import io.ecochain.weaver.platform.domain.model.RuntimeReadiness.Challenge;
import io.ecochain.weaver.platform.domain.model.RuntimeReadiness.Outcome;
import io.ecochain.weaver.platform.domain.model.RuntimeReadiness.Phase;
import io.ecochain.weaver.platform.domain.model.RuntimeReadiness.Receipt;
import io.ecochain.weaver.platform.domain.model.RuntimeReadinessDigests;
import io.ecochain.weaver.platform.domain.repository.RuntimeReadinessRepository;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.function.Supplier;

/** Persists the challenge before crossing the external readiness verification boundary. */
@Service
public final class RuntimeReadinessService {
    private final RuntimeReadinessRepository repository;
    private final Supplier<UUID> ids;
    private final Clock clock;

    public RuntimeReadinessService(RuntimeReadinessRepository repository, Supplier<UUID> ids, Clock clock) {
        this.repository = repository;
        this.ids = ids;
        this.clock = clock;
    }

    public Receipt verify(Request request, RuntimeReadinessVerifier verifier) {
        if (request == null || verifier == null) throw new IllegalArgumentException("invalid-runtime-readiness-request");
        UUID challengeId = ids.get();
        // PostgreSQL TIMESTAMPTZ preserves microseconds, so canonicalize before
        // hashing. This keeps the persisted challenge digest stable on reload.
        Instant challengedAt = clock.instant().truncatedTo(ChronoUnit.MICROS);
        String digest = RuntimeReadinessDigests.challenge(challengeId, request.runtimeId(), request.jobId(),
                request.phase(), request.runtimeInstanceId(), request.runtimeReleaseDigest(),
                request.compositionSetDigest(), request.bindingSetDigest(), request.incarnationId(),
                request.configDigest(), request.fencingToken(), challengedAt);
        Challenge challenge = new Challenge(challengeId, request.runtimeId(), request.jobId(), request.phase(),
                request.runtimeInstanceId(), request.runtimeReleaseDigest(), request.compositionSetDigest(), request.bindingSetDigest(),
                request.incarnationId(), request.configDigest(), request.fencingToken(), digest, challengedAt);
        RuntimeReadinessRepository.Reservation reservation = repository.reserve(challenge);
        if (!reservation.created()) return reservation.receipt();
        try {
            RuntimeReadinessVerifier.Verification verification = verifier.verify(challenge);
            Outcome outcome = verification == null ? Outcome.UNKNOWN : verification.outcome();
            if (outcome != Outcome.READY && outcome != Outcome.REJECTED) outcome = Outcome.UNKNOWN;
            if (outcome == Outcome.UNKNOWN) return repository.decideUnknown(challenge.id(), challenge.challengeDigest(),
                    "verification-uncertain", RuntimeReadinessDigests.sha256("unknown-evidence"), null);
            return repository.decide(challenge.id(), challenge.challengeDigest(), outcome,
                    verification.reasonCode(), verification.evidenceDigest(), clock.instant());
        } catch (RuntimeException uncertain) {
            return repository.decideUnknown(challenge.id(), challenge.challengeDigest(),
                    "verification-uncertain", RuntimeReadinessDigests.sha256("unknown-evidence"), null);
        }
    }

    public record Request(UUID runtimeId, UUID jobId, Phase phase, String runtimeReleaseDigest,
                          String runtimeInstanceId, String compositionSetDigest, String bindingSetDigest, UUID incarnationId,
                          String configDigest, long fencingToken) {}
}
