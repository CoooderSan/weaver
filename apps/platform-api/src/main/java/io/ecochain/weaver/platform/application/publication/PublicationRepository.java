package io.ecochain.weaver.platform.application.publication;

import io.ecochain.weaver.platform.domain.model.AgentVersion;
import java.util.Optional;
import java.util.UUID;

public interface PublicationRepository {
    Optional<AgentVersion> replay(String principal, String key, String requestHash);
    Result create(String principal, String key, UUID agentId, PublicationRequest request, PublicationRequest.Approved approved);
    record Result(boolean created, AgentVersion version) {}
}
