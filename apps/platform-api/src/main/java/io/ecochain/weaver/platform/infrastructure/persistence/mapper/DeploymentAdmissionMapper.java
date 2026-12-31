package io.ecochain.weaver.platform.infrastructure.persistence.mapper;

import io.ecochain.weaver.platform.application.admission.DeploymentAdmissions;
import org.apache.ibatis.annotations.*;
import java.time.OffsetDateTime;
import java.util.UUID;

@Mapper
public interface DeploymentAdmissionMapper {
    record Command(String requestHash, UUID resultId) {}
    record State(UUID deploymentId, UUID revisionId, UUID agentVersionId, UUID runtimeId, String endpoint,
                 String bundleCanonical, String requestDigest, String status, int attemptCount,
                 String reasonCode, OffsetDateTime observedAt, String receiptCanonical) {}
    record Replay(UUID id, UUID deploymentId, boolean sameInput) {}
    record DeploymentRow(UUID id, String name, UUID activeRevisionId, OffsetDateTime createdAt) {}
    record SelectedRevision(UUID revisionId, UUID deploymentId, UUID agentVersionId, UUID runtimeId,
                            String artifactDigest, String manifestJson) {}

    @Select("SELECT id,name,active_revision_id,created_at FROM deployment WHERE id=#{id}")
    DeploymentRow deployment(UUID id);

    @Select("SELECT request_hash,result_id FROM deployment_command WHERE principal=#{principal} AND idempotency_key=#{key}")
    @Options(useCache=false, flushCache=Options.FlushCachePolicy.TRUE)
    Command command(@Param("principal") String principal, @Param("key") String key);
    @Insert("""
        INSERT INTO deployment_command(principal,idempotency_key,request_hash,result_id)
        VALUES(#{principal},#{key},#{hash},#{id}) ON CONFLICT(principal,idempotency_key) DO NOTHING
        """)
    int insertCommand(@Param("principal") String principal,@Param("key") String key,@Param("hash") String hash,@Param("id") UUID id);
    @Select("SELECT endpoint FROM runtime_registration WHERE id=#{id} FOR UPDATE")
    String lockEndpoint(UUID id);
    @Insert("""
        INSERT INTO deployment_admission_bundle(revision_id,deployment_id,agent_version_id,runtime_id,endpoint,bundle_canonical,request_digest)
        VALUES(#{revision},#{deployment},#{version},#{runtime},#{endpoint},#{canonical},#{digest})
        """)
    int insertBundle(@Param("revision") UUID revision,@Param("deployment") UUID deployment,@Param("version") UUID version,
                     @Param("runtime") UUID runtime,@Param("endpoint") String endpoint,@Param("canonical") String canonical,@Param("digest") String digest);
    @Insert("INSERT INTO deployment_admission_job(revision_id,available_at) VALUES(#{id},clock_timestamp())")
    int insertJob(UUID id);
    @Select("""
        SELECT b.deployment_id,b.revision_id,b.agent_version_id,b.runtime_id,b.endpoint,b.bundle_canonical,
          b.request_digest,j.status,j.attempt_count,j.reason_code,j.observed_at,j.receipt_canonical
        FROM deployment_admission_bundle b JOIN deployment_admission_job j ON j.revision_id=b.revision_id
        WHERE b.deployment_id=#{id}
        """)
    @Options(useCache=false, flushCache=Options.FlushCachePolicy.TRUE)
    State state(UUID id);
    @Update("""
        UPDATE deployment_admission_job j SET status='PENDING',cycle_attempts=0,available_at=clock_timestamp(),
          lease_owner=NULL,lease_expires_at=NULL,fencing_token=fencing_token+1,reason_code=NULL,observed_at=clock_timestamp()
        FROM deployment_admission_bundle b WHERE b.revision_id=j.revision_id AND b.deployment_id=#{id}
          AND j.status IN ('UNKNOWN','REJECTED') AND j.available_at IS NULL
          AND (j.lease_expires_at IS NULL OR j.lease_expires_at<=clock_timestamp())
        """)
    int retry(UUID id);
    @Select(value="""
        WITH candidate AS (
          SELECT revision_id FROM deployment_admission_job
          WHERE status IN ('PENDING','UNKNOWN') AND available_at<=clock_timestamp()
            AND (lease_expires_at IS NULL OR lease_expires_at<=clock_timestamp())
          ORDER BY available_at,revision_id FOR UPDATE SKIP LOCKED LIMIT 1
        ), claimed AS (
          UPDATE deployment_admission_job j SET lease_owner=#{owner},fencing_token=fencing_token+1,
            lease_expires_at=clock_timestamp()+#{seconds}*INTERVAL '1 second',
            attempt_count=attempt_count+1,cycle_attempts=cycle_attempts+1
          FROM candidate c WHERE j.revision_id=c.revision_id RETURNING j.*
        ) SELECT c.revision_id,b.runtime_id,b.endpoint,b.bundle_canonical AS canonical,
                 c.lease_owner AS owner,c.fencing_token AS fence,c.cycle_attempts AS attempts
          FROM claimed c JOIN deployment_admission_bundle b ON b.revision_id=c.revision_id
        """, affectData=true)
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    DeploymentAdmissions.Work claim(@Param("owner") UUID owner,@Param("seconds") int seconds);
    @Update("""
        UPDATE deployment_admission_job SET status=#{status},reason_code=#{code},receipt_canonical=#{receipt},
          available_at=CASE WHEN CAST(#{delay} AS INTEGER) IS NULL THEN NULL ELSE clock_timestamp()+#{delay}*INTERVAL '1 second' END,
          observed_at=clock_timestamp(),lease_owner=NULL,lease_expires_at=NULL
        WHERE revision_id=#{work.revisionId} AND lease_owner=#{work.owner} AND fencing_token=#{work.fence}
          AND lease_expires_at>clock_timestamp() AND status IN ('PENDING','UNKNOWN')
        """)
    int finish(@Param("work") DeploymentAdmissions.Work work,@Param("status") String status,@Param("code") String code,
               @Param("receipt") String receipt,@Param("delay") Integer delay);
    @Select("SELECT id FROM deployment WHERE id=#{id} FOR UPDATE")
    UUID lockDeployment(UUID id);
    @Select("SELECT active_revision_id FROM deployment WHERE id=#{id}")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    UUID selected(UUID id);
    @Select("""
        SELECT r.id AS revision_id,r.deployment_id,r.agent_version_id,r.runtime_id,
          v.digest AS artifact_digest,v.manifest::text AS manifest_json
        FROM deployment d JOIN deployment_revision r ON r.id=d.active_revision_id
          JOIN agent_version v ON v.id=r.agent_version_id WHERE d.id=#{id}
        """)
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    SelectedRevision selectedRevision(UUID id);
    @Select("SELECT mcp_servers::text FROM deployment_revision_mcp_servers WHERE revision_id=#{id}")
    String frozenServers(UUID id);

    @Select("SELECT status FROM deployment_admission_job WHERE revision_id=#{id} FOR UPDATE")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    String lockStatus(UUID id);
    @Select("""
        SELECT lower(split_part(v.artifact_uri,':',1))='weaver-agent-data' OR v.manifest->>'kind'='agent-data'
               OR EXISTS(SELECT 1 FROM agent_publication p WHERE p.agent_version_id=v.id)
        FROM deployment_revision r JOIN agent_version v ON v.id=r.agent_version_id WHERE r.id=#{id}
        """)
    Boolean managed(UUID id);
    @Select("SELECT pg_advisory_xact_lock(hashtextextended(#{identity},0))")
    String lockRunKey(String identity);
    @Select("""
        SELECT r.id,d.deployment_id,r.input=CAST(#{input} AS jsonb) AS same_input FROM platform_run r
        JOIN deployment_revision d ON d.id=r.deployment_revision_id
        WHERE r.idempotency_scope=#{scope} AND r.idempotency_key=#{key}
        """)
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    Replay run(@Param("scope") String scope,@Param("key") String key,@Param("input") String input);
}
