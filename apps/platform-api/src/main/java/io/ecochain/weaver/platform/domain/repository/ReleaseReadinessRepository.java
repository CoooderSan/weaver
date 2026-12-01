package io.ecochain.weaver.platform.domain.repository;

import io.ecochain.weaver.platform.domain.model.ReleaseReadinessIdentity;

import java.time.Instant;
import java.util.Optional;

/** Persistence port for release-scoped admission readiness. */
public interface ReleaseReadinessRepository {
    /** Records or refreshes readiness for one immutable release tuple. */
    void markReady(ReleaseReadinessIdentity identity, String receiptDigest, Instant readyAt);

    boolean isReady(ReleaseReadinessIdentity identity);

    Optional<Instant> readyAt(ReleaseReadinessIdentity identity);
}
