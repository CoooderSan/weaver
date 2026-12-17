package io.ecochain.weaver.platform.domain.repository;

import io.ecochain.weaver.platform.domain.model.InvokerRunHistory;
import io.ecochain.weaver.platform.domain.model.RunQuery;
import io.ecochain.weaver.platform.domain.model.RunSummary;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PlatformReadRepository {
    List<RunSummary> listRuns(RunQuery query);

    /**
     * 这把 Key 作为调用方发起的 Run，新到旧。不返回密钥或证据原文。
     *
     * @param invokerId 调用方
     * @return 历史；可空
     */
    List<InvokerRunHistory> listInvokerRuns(UUID invokerId);

    Optional<RunSummary> findLineage(UUID id);
    Optional<DeploymentRow> findDeployment(UUID id);

    record DeploymentRow(UUID id, String name, UUID activeRevisionId, Instant createdAt,
                         UUID agentId, String agentName, UUID agentVersionId, String version,
                         UUID runtimeId, String runtimeName, int revision, String configurationJson,
                         String admissionSource) {}
}
