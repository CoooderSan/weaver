package io.ecochain.weaver.platform.infrastructure.persistence.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.OffsetDateTime;
import java.util.UUID;

@Mapper
public interface AuditCommandMapper {
    @Insert("""
            INSERT INTO audit_record(id, actor, action, resource_type, resource_id, details, occurred_at)
            VALUES (#{id}, #{actor}, #{action}, #{resourceType}, #{resourceId},
                    CAST(#{detailsJson} AS jsonb), #{occurredAt})
            """)
    int append(@Param("id") UUID id,
               @Param("actor") String actor,
               @Param("action") String action,
               @Param("resourceType") String resourceType,
               @Param("resourceId") String resourceId,
               @Param("detailsJson") String detailsJson,
               @Param("occurredAt") OffsetDateTime occurredAt);
}
