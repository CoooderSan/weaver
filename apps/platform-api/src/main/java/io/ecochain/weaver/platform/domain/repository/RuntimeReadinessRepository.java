package io.ecochain.weaver.platform.domain.repository;

import io.ecochain.weaver.platform.domain.model.RuntimeReadiness.Challenge;
import io.ecochain.weaver.platform.domain.model.RuntimeReadiness.Outcome;
import io.ecochain.weaver.platform.domain.model.RuntimeReadiness.Receipt;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface RuntimeReadinessRepository {
    Reservation reserve(Challenge challenge);

    Receipt decide(UUID challengeId, String challengeDigest, Outcome outcome, String reasonCode,
                   String evidenceDigest, Instant decidedAt);

    Receipt decideUnknown(UUID challengeId, String challengeDigest, String reasonCode,
                          String evidenceDigest, Instant decidedAt);

    Optional<Receipt> find(UUID challengeId);

    record Reservation(boolean created, Receipt receipt) {}
}
