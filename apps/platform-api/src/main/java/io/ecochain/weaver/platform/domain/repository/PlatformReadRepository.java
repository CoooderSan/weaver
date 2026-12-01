package io.ecochain.weaver.platform.domain.repository;

import io.ecochain.weaver.platform.domain.model.RunQuery;
import io.ecochain.weaver.platform.domain.model.RunSummary;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PlatformReadRepository {
    List<RunSummary> listRuns(RunQuery query);
    Optional<RunSummary> findLineage(UUID id);
    Optional<DeploymentRow> findDeployment(UUID id);

    record DeploymentRow(UUID id, String name, UUID activeRevisionId, Instant createdAt,
                         UUID agentId, String agentName, UUID agentVersionId, String version,
                         UUID runtimeId, String runtimeName, int revision, String configurationJson,
                         String admissionSource) {}
}
