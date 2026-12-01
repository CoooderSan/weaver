package io.ecochain.weaver.platform.infrastructure.persistence.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Options;
import java.time.OffsetDateTime;
import java.util.UUID;

/** Explicit affected-row semantics for immutable command and content writes. */
@Mapper
public interface PublicationCommandMapper {
    record Command(String requestHash, UUID resultId) {}
    record Stored(String documentCanonical, String artifactDigest, UUID runtimeId, String catalogDigest,
                  UUID hostStateLineageId, UUID runtimeInstalledAgentId, String sourceKind) {}

    @Select("SELECT request_hash, result_id FROM resource_command WHERE principal=#{principal} AND operation='agent.publish' AND idempotency_key=#{key}")
    // NEVER propagation still binds a SqlSession: do not replay a cached pre-Host miss.
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    Command command(@Param("principal") String principal, @Param("key") String key);

    @Insert("""
            INSERT INTO resource_command(principal,operation,idempotency_key,request_hash,result_id,created_at)
            VALUES(#{principal},'agent.publish',#{key},#{hash},#{resultId},#{now})
            ON CONFLICT (principal,operation,idempotency_key) DO NOTHING
            """)
    int claim(@Param("principal") String principal, @Param("key") String key, @Param("hash") String hash,
              @Param("resultId") UUID resultId, @Param("now") OffsetDateTime now);

    @Insert("""
            INSERT INTO agent_artifact_document(digest,document_canonical,created_at) VALUES(#{digest},#{canonical},#{now})
            ON CONFLICT(digest) DO NOTHING
            """)
    int insertDocument(@Param("digest") String digest, @Param("canonical") String canonical, @Param("now") OffsetDateTime now);

    @Select("SELECT document_canonical FROM agent_artifact_document WHERE digest=#{digest}")
    String document(@Param("digest") String digest);

    @Insert("""
            INSERT INTO agent_publication(agent_version_id,artifact_digest,runtime_id,catalog_digest,host_state_lineage_id,
              runtime_installed_agent_id,source_kind,created_at)
            VALUES(#{versionId},#{digest},#{runtimeId},#{catalogDigest},#{lineageId},#{installationId},#{sourceKind},#{now})
            """)
    int insertPublication(@Param("versionId") UUID versionId, @Param("digest") String digest,
                          @Param("runtimeId") UUID runtimeId, @Param("catalogDigest") String catalogDigest,
                          @Param("lineageId") UUID lineageId, @Param("installationId") UUID installationId,
                          @Param("sourceKind") String sourceKind,
                          @Param("now") OffsetDateTime now);

    @Select("""
            SELECT d.document_canonical,p.artifact_digest,p.runtime_id,p.catalog_digest,p.host_state_lineage_id,
              p.runtime_installed_agent_id,p.source_kind
            FROM agent_publication p JOIN agent_artifact_document d ON d.digest=p.artifact_digest
            WHERE p.agent_version_id=#{versionId}
            """)
    Stored stored(@Param("versionId") UUID versionId);
}
