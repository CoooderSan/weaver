package io.ecochain.weaver.platform.infrastructure.persistence.mapper;

import org.apache.ibatis.annotations.*;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Mapper
public interface TemplateMapper {
    record Draft(UUID id, String name, String description, long draftRevision, String draftCanonical,
                 OffsetDateTime createdAt, OffsetDateTime updatedAt) {}
    record Version(UUID id, UUID templateId, String version, String responseCanonical, String documentCanonical,
                   String digest, UUID runtimeId, OffsetDateTime createdAt) {}
    record Command(String requestHash, String responseCanonical, UUID templateId, UUID versionId, String operation) {}

    @Select("SELECT * FROM agent_template WHERE id=#{id}")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    Draft draft(UUID id);

    @Select("SELECT * FROM agent_template WHERE id=#{id} FOR UPDATE")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    Draft lock(UUID id);

    @Select("SELECT EXISTS(SELECT 1 FROM agent_template WHERE (created_at,id) < (#{at},#{id}))")
    boolean moreDrafts(@Param("at") OffsetDateTime at,@Param("id") UUID id);

    @Select("SELECT EXISTS(SELECT 1 FROM agent_template_version WHERE template_id=#{templateId} AND (created_at,id) < (#{at},#{id}))")
    boolean moreVersions(@Param("templateId") UUID templateId,@Param("at") OffsetDateTime at,@Param("id") UUID id);

    @Select("""
        <script>WITH candidates AS (SELECT * FROM agent_template
        <if test="at != null">WHERE (created_at,id) &lt; (#{at},#{id})</if>
        ORDER BY created_at DESC,id DESC LIMIT #{limit}), bounded AS (
        SELECT *, coalesce(sum(octet_length(draft_canonical)+octet_length(to_json(name)::text)+octet_length(to_json(description)::text)+1024)
        OVER (ORDER BY created_at DESC,id DESC ROWS BETWEEN UNBOUNDED PRECEDING AND 1 PRECEDING),0) AS prior_bytes
        FROM candidates) SELECT * FROM bounded WHERE prior_bytes &lt; #{budget}
        OR id IN (SELECT id FROM candidates ORDER BY created_at DESC,id DESC LIMIT 2)
        ORDER BY created_at DESC,id DESC</script>
        """)
    List<Draft> list(@Param("at") OffsetDateTime at,@Param("id") UUID id,@Param("limit") int limit,@Param("budget") int budget);

    @Select("SELECT * FROM agent_template_version WHERE template_id=#{templateId} AND id=#{id}")
    Version version(@Param("templateId") UUID templateId,@Param("id") UUID id);

    @Select("""
        <script>WITH candidates AS (SELECT * FROM agent_template_version WHERE template_id=#{templateId}
        <if test="at != null">AND (created_at,id) &lt; (#{at},#{id})</if>
        ORDER BY created_at DESC,id DESC LIMIT #{limit}), bounded AS (
        SELECT *, coalesce(sum(octet_length(response_canonical))
        OVER (ORDER BY created_at DESC,id DESC ROWS BETWEEN UNBOUNDED PRECEDING AND 1 PRECEDING),0) AS prior_bytes
        FROM candidates) SELECT * FROM bounded WHERE prior_bytes &lt; #{budget}
        OR id IN (SELECT id FROM candidates ORDER BY created_at DESC,id DESC LIMIT 2)
        ORDER BY created_at DESC,id DESC</script>
        """)
    List<Version> versions(@Param("templateId") UUID templateId,@Param("at") OffsetDateTime at,
                          @Param("id") UUID id,@Param("limit") int limit,@Param("budget") int budget);

    @Insert("""
        INSERT INTO agent_template(id,name,description,draft_revision,draft_canonical,created_at,updated_at)
        VALUES(#{id},#{name},#{description},#{draftRevision},#{draftCanonical},#{createdAt},#{updatedAt})
        """)
    int insert(Draft draft);

    @Update("""
        UPDATE agent_template SET name=#{name},description=#{description},draft_revision=#{draftRevision},
        draft_canonical=#{draftCanonical},updated_at=#{updatedAt}
        WHERE id=#{id} AND draft_revision=#{draftRevision}-1
        """)
    int save(Draft draft);

    @Insert("""
        INSERT INTO agent_template_version(id,template_id,version,response_canonical,document_canonical,digest,runtime_id,created_at)
        VALUES(#{id},#{templateId},#{version},#{responseCanonical},#{documentCanonical},#{digest},#{runtimeId},#{createdAt})
        ON CONFLICT(template_id,version) DO NOTHING
        """)
    int publish(Version version);

    @Select("""
        SELECT c.request_hash,r.response_canonical,r.template_id,r.version_id,r.operation FROM agent_template_command c
        JOIN agent_template_command_result r ON r.id=c.result_id AND r.operation=c.operation
        WHERE c.principal=#{principal} AND c.operation=#{operation} AND c.idempotency_key=#{key}
        """)
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    Command command(@Param("principal") String principal,@Param("operation") String operation,@Param("key") String key);

    @Insert("""
        INSERT INTO agent_template_command(principal,operation,idempotency_key,request_hash,result_id)
        VALUES(#{principal},#{operation},#{key},#{hash},#{resultId}) ON CONFLICT DO NOTHING
        """)
    int claim(@Param("principal") String principal,@Param("operation") String operation,@Param("key") String key,
              @Param("hash") String hash,@Param("resultId") UUID resultId);

    @Insert("""
        INSERT INTO agent_template_command_result(id,template_id,version_id,operation,response_canonical)
        VALUES(#{id},#{templateId},#{versionId},#{operation},#{response})
        """)
    int result(@Param("id") UUID id,@Param("templateId") UUID templateId,@Param("versionId") UUID versionId,
               @Param("operation") String operation,@Param("response") String response);
}
