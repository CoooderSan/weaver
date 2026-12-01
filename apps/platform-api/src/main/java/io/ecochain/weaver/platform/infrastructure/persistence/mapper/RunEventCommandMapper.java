package io.ecochain.weaver.platform.infrastructure.persistence.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.OffsetDateTime;
import java.util.UUID;

@Mapper
public interface RunEventCommandMapper {
    @Insert("""
            INSERT INTO run_event(run_id, session_id, cursor, event_type, payload, occurred_at)
            VALUES (#{runId}, #{sessionId}, #{cursor}, #{eventType}, CAST(#{payloadJson} AS jsonb), #{occurredAt})
            ON CONFLICT (run_id, cursor) DO NOTHING
            """)
    int insertIfNew(@Param("runId") UUID runId,
                    @Param("sessionId") String sessionId,
                    @Param("cursor") long cursor,
                    @Param("eventType") String eventType,
                    @Param("payloadJson") String payloadJson,
                    @Param("occurredAt") OffsetDateTime occurredAt);

    @Select("""
            SELECT event_type = #{eventType}
               AND session_id = #{sessionId}
               AND payload = CAST(#{payloadJson} AS jsonb)
               AND occurred_at = #{occurredAt}
            FROM run_event
            WHERE run_id = #{runId} AND cursor = #{cursor}
            """)
    Boolean contentMatches(@Param("runId") UUID runId,
                           @Param("sessionId") String sessionId,
                           @Param("cursor") long cursor,
                           @Param("eventType") String eventType,
                           @Param("payloadJson") String payloadJson,
                           @Param("occurredAt") OffsetDateTime occurredAt);
}
