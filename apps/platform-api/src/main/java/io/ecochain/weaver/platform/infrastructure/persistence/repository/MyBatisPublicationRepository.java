package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import io.ecochain.weaver.platform.application.publication.*;
import io.ecochain.weaver.platform.domain.model.AgentVersion;
import io.ecochain.weaver.platform.domain.repository.AgentVersionRepository;
import io.ecochain.weaver.platform.domain.repository.AuditRepository;
import io.ecochain.weaver.platform.infrastructure.persistence.mapper.PublicationCommandMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import java.net.URI;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

@Repository
public class MyBatisPublicationRepository implements PublicationRepository {
    private final PublicationCommandMapper commands;
    private final AgentVersionRepository versions;
    private final AuditRepository audits;
    private final Clock clock;
    private final Supplier<UUID> ids;

    public MyBatisPublicationRepository(PublicationCommandMapper commands, AgentVersionRepository versions,
                                        AuditRepository audits, Clock clock, Supplier<UUID> ids) {
        this.commands = commands; this.versions = versions; this.audits = audits;
        this.clock = clock; this.ids = ids;
    }

    @Override
    public Optional<AgentVersion> replay(String principal, String key, String hash) {
        var command = commands.command(principal, key);
        if (command == null) return Optional.empty();
        if (!command.requestHash().equals(hash)) throw new PublicationException(PublicationException.Kind.IDEMPOTENCY_CONFLICT);
        AgentVersion version = versions.findById(command.resultId()).orElseThrow(MyBatisPublicationRepository::integrity);
        var stored = commands.stored(command.resultId());
        if (stored == null) throw integrity();
        try {
            var document = WeaverCanonicalJson.parse(stored.documentCanonical());
            var manifest = AgentAdmissionProtocol.readJson(version.manifestJson());
            AgentAdmissionProtocol.fields(manifest, "schemaVersion", "kind", "runtimeReleaseDigest", "compositionId");
            if (!version.digest().equals(stored.artifactDigest())
                    || !version.digest().equals(WeaverCanonicalJson.digest(document))
                    || !version.artifactUri().toString().equals("weaver-agent-data:" + version.digest())
                    || !manifest.path("schemaVersion").equals(document.path("schemaVersion"))
                    || !manifest.path("kind").equals(document.path("kind"))
                    || !manifest.path("runtimeReleaseDigest").equals(document.path("runtimeReleaseDigest"))
                    || !manifest.path("compositionId").equals(document.path("compositionId"))) throw integrity();
        } catch (IllegalArgumentException failure) { throw integrity(); }
        return Optional.of(version);
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result create(String principal, String key, UUID agentId, PublicationRequest request, PublicationRequest.Approved approved) {
        // Lock only the command key, never hold a DB transaction across the Host catalog call.
        UUID commandResult = ids.get();
        OffsetDateTime now = OffsetDateTime.now(clock).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        if (commands.claim(principal, key, request.requestHash(), commandResult, now) == 0) {
            return new Result(false, replay(principal, key, request.requestHash()).orElseThrow(MyBatisPublicationRepository::integrity));
        }
        var artifact = approved.artifact();
        String digest = artifact.path("digest").asText();
        UUID installationId = null;
        commands.insertDocument(digest, approved.canonical(), now);
        if (!approved.canonical().equals(commands.document(digest))) throw integrity();
        // Retain the existing label/digest uniqueness and version audit semantics, using the claimed ID.
        AgentVersion version = new AgentVersion(commandResult, agentId, request.version(), URI.create(artifact.path("uri").asText()),
                digest, WeaverCanonicalJson.serialize(artifact.get("manifest")), now.toInstant());
        switch (versions.saveIfAbsent(version)) {
            case VERSION_EXISTS, DIGEST_EXISTS -> throw new PublicationException(PublicationException.Kind.VERSION_CONFLICT);
            case SAVED -> { }
        }
        if (commands.insertPublication(version.id(), digest, request.runtimeId(), approved.catalogDigest(),
                approved.lineageId(), installationId, request.sourceKind(), now) != 1) throw integrity();
        audits.append(ids.get(), principal, "agent-version.created", "agent-version", version.id().toString(), "{}", now.toInstant());
        return new Result(true, version);
    }

    private static PublicationException integrity() { return new PublicationException(PublicationException.Kind.STATE_INTEGRITY); }
}
