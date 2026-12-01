package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import io.ecochain.weaver.platform.domain.repository.OutboxRepository;
import io.ecochain.weaver.platform.infrastructure.persistence.dataobject.OutboxDataObject;
import io.ecochain.weaver.platform.infrastructure.persistence.mapper.OutboxCommandMapper;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

@Repository
public class MyBatisOutboxRepository implements OutboxRepository {
    private final OutboxCommandMapper commands;

    public MyBatisOutboxRepository(OutboxCommandMapper commands) {
        this.commands = commands;
    }

    @Override
    public List<WorkItem> claim(String leaseOwner, int limit, Duration leaseDuration, Instant now) {
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("limit must be between 1 and 1000");
        return commands.claimPending(leaseOwner, limit, now.plus(leaseDuration).atOffset(ZoneOffset.UTC),
                        now.atOffset(ZoneOffset.UTC)).stream()
                .map(this::toDomain)
                .toList();
    }

    @Override
    public boolean publish(UUID eventId, String leaseOwner, long fencingToken, Instant now) {
        return commands.publish(eventId, leaseOwner, fencingToken, now.atOffset(ZoneOffset.UTC)) == 1;
    }

    @Override
    public boolean retry(UUID eventId, String leaseOwner, long fencingToken, Instant availableAt) {
        return commands.retry(eventId, leaseOwner, fencingToken, availableAt.atOffset(ZoneOffset.UTC)) == 1;
    }

    private WorkItem toDomain(OutboxDataObject value) {
        return new WorkItem(value.getId(), value.getAggregateId(), value.getEventType(), value.getPayload(),
                value.getFencingToken(), value.getAttemptCount());
    }
}
