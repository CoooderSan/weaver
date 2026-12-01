package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import io.ecochain.weaver.platform.domain.repository.AuditRepository;
import io.ecochain.weaver.platform.infrastructure.persistence.mapper.AuditCommandMapper;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

@Repository
public class MyBatisAuditRepository implements AuditRepository {
    private final AuditCommandMapper mapper;

    public MyBatisAuditRepository(AuditCommandMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public void append(UUID id, String actor, String action, String resourceType,
                       String resourceId, String detailsJson, Instant occurredAt) {
        if (mapper.append(id, actor, action, resourceType, resourceId, detailsJson,
                occurredAt.atOffset(ZoneOffset.UTC)) != 1) {
            throw new IllegalStateException("audit record was not appended");
        }
    }
}
