package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import io.ecochain.weaver.platform.domain.repository.RunEventRepository;
import io.ecochain.weaver.platform.infrastructure.persistence.mapper.RunEventCommandMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

@Repository
public class MyBatisRunEventRepository implements RunEventRepository {
    private final RunEventCommandMapper mapper;

    public MyBatisRunEventRepository(RunEventCommandMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    @Transactional
    public boolean appendIfNew(UUID runId, String sessionId, long cursor, String eventType,
                               String payloadJson, Instant occurredAt) {
        var occurredAtUtc = occurredAt.truncatedTo(ChronoUnit.MICROS).atOffset(ZoneOffset.UTC);
        if (mapper.insertIfNew(runId, sessionId, cursor, eventType, payloadJson, occurredAtUtc) == 1) {
            return true;
        }
        if (Boolean.TRUE.equals(mapper.contentMatches(
                runId, sessionId, cursor, eventType, payloadJson, occurredAtUtc))) {
            return false;
        }
        throw new EventCursorConflictException(runId, cursor);
    }
}
