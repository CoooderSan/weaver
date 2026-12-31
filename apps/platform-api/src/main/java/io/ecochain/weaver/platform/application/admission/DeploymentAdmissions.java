package io.ecochain.weaver.platform.application.admission;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import io.ecochain.weaver.platform.domain.model.Deployment;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface DeploymentAdmissions {
    record Source(String canonical, String digest, UUID runtimeId, String catalogDigest,
                  UUID lineageId, UUID runtimeInstalledAgentId, String sourceKind) {}
    record Created(boolean created, Deployment deployment) {}
    record Work(UUID revisionId, UUID runtimeId, String endpoint, String canonical, UUID owner, long fence, int attempts) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record View(UUID deploymentId, UUID deploymentRevisionId, UUID agentVersionId, UUID runtimeId,
                String requestDigest, String admissionSource, String status, int attempts,
                String reasonCode, Instant observedAt, Receipt receipt) {}
    record Receipt(String requestDigest, UUID hostStateLineageId, Instant admittedAt) {}
    Source source(UUID versionId);
    Optional<Deployment> replay(String principal, String key, String hash);
    /**
     * @param mcpServersJson 规范化 sibling mcpServers；null/[] 表示不挂 remote
     */
    Created create(String principal, String key, String hash, String name, UUID versionId, UUID runtimeId,
                   UUID revisionId, String endpoint, JsonNode bundle, String mcpServersJson);
    View view(UUID deploymentId);
    View retry(UUID deploymentId);
    Optional<Work> claim(UUID owner, int leaseSeconds);
    boolean ready(Work work, JsonNode receipt);
    boolean failed(Work work, String status, String code, Integer delaySeconds);
    /** Called inside the Run creation transaction; serializes keys before looking up prior Runs. */
    Optional<UUID> replayRun(UUID deploymentId, String inputJson, String scope, String key);
    /** Locks selected revision and returns its ID; validates managed readiness under that same transaction. */
    UUID selectForRun(UUID deploymentId);

    /**
     * 拒绝落链用的修订锁：Deployment 必须存在且有 active revision，不要求 READY / runtime OPEN
     *
     * <p>原因：401/403 审计不能走派发选路；未就绪仍要留下可回读链。缺失 Deployment 仍 404。</p>
     *
     * @param deploymentId Deployment；不可空
     * @return 当前 active revision 身份
     */
    LockedRevision lockRevisionForDeniedAudit(UUID deploymentId);

    /**
     * 拒绝落链锁定的修订身份
     *
     * @param revisionId     修订 ID
     * @param agentVersionId Agent 版本
     * @param runtimeId      Runtime
     */
    record LockedRevision(UUID revisionId, UUID agentVersionId, UUID runtimeId) {}
}
