package io.ecochain.weaver.platform.application;

import io.ecochain.weaver.platform.domain.model.AgentVersion;
import io.ecochain.weaver.platform.domain.repository.AgentVersionRepository;
import io.ecochain.weaver.platform.domain.repository.AuditRepository;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Supplier;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CreateAgentVersionService {
    private final AgentVersionRepository versions;
    private final AuditRepository audits;
    private final Clock clock;
    private final Supplier<UUID> ids;

    public CreateAgentVersionService(AgentVersionRepository versions, AuditRepository audits,
                                     Clock clock, Supplier<UUID> ids) {
        this.versions = versions;
        this.audits = audits;
        this.clock = clock;
        this.ids = ids;
    }

    @Transactional
    public AgentVersion create(UUID agentId, String version, URI artifactUri,
                               String digest, String manifestJson, String actor) {
        Instant now = Instant.now(clock);
        AgentVersion created = new AgentVersion(ids.get(), agentId, version, artifactUri,
                digest, manifestJson, now);
        switch (versions.saveIfAbsent(created)) {
            case VERSION_EXISTS -> throw new AgentVersionAlreadyExistsException(agentId, version);
            case DIGEST_EXISTS -> throw new AgentVersionDigestAlreadyExistsException(agentId, digest);
            case SAVED -> {
                audits.append(ids.get(), actor, "agent-version.created", "agent-version",
                        created.id().toString(), "{}", now);
                return created;
            }
        }
        throw new IllegalStateException("unhandled agent version save outcome");
    }
}
