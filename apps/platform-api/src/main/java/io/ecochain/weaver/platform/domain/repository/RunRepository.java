package io.ecochain.weaver.platform.domain.repository;

import io.ecochain.weaver.platform.domain.model.Run;
import io.ecochain.weaver.platform.domain.model.RunStatus;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface RunRepository {
    CreationResult createIdempotently(Run run, String idempotencyScope, String idempotencyKey);

    Optional<Run> findById(UUID runId);

    boolean transition(UUID runId, RunStatus expected, RunStatus target, long expectedVersion, Instant now);

    List<Run> claimDispatchable(String leaseOwner, int limit, Duration leaseDuration, Instant now);

    Optional<Run> claimDispatchable(UUID runId, String leaseOwner, Duration leaseDuration, Instant now);

    boolean renewLease(UUID runId, String leaseOwner, long fencingToken, Duration leaseDuration, Instant now);

    record CreationResult(Run run, boolean created) {}
}
