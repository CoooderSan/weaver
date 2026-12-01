package io.ecochain.weaver.platform.domain.repository;

import io.ecochain.weaver.platform.domain.model.AgentVersion;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface AgentVersionRepository {
    SaveOutcome saveIfAbsent(AgentVersion version);

    Optional<AgentVersion> findById(UUID id);

    Optional<AgentVersion> findByAgentIdAndVersion(UUID agentId, String version);

    List<AgentVersion> listByAgentId(UUID agentId);

    enum SaveOutcome {
        SAVED,
        VERSION_EXISTS,
        DIGEST_EXISTS
    }
}
