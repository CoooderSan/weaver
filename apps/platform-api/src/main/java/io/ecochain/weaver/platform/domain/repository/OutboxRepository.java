package io.ecochain.weaver.platform.domain.repository;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public interface OutboxRepository {
    List<WorkItem> claim(String leaseOwner, int limit, Duration leaseDuration, Instant now);

    boolean publish(UUID eventId, String leaseOwner, long fencingToken, Instant now);

    boolean retry(UUID eventId, String leaseOwner, long fencingToken, Instant availableAt);

    record WorkItem(UUID eventId, UUID aggregateId, String eventType, String payloadJson,
                    long fencingToken, int attemptCount) {}
}
