package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.domain.model.AgentVersion;
import io.ecochain.weaver.platform.domain.repository.AgentVersionRepository;
import io.ecochain.weaver.platform.infrastructure.persistence.dataobject.AgentVersionDataObject;
import io.ecochain.weaver.platform.infrastructure.persistence.mapper.AgentVersionMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Repository;
import org.postgresql.util.PSQLException;

import java.net.URI;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class MyBatisAgentVersionRepository implements AgentVersionRepository {
    private final AgentVersionMapper mapper;
    private final ObjectMapper objectMapper;

    public MyBatisAgentVersionRepository(AgentVersionMapper mapper, ObjectMapper objectMapper) {
        this.mapper = mapper;
        this.objectMapper = objectMapper;
    }

    @Override
    public SaveOutcome saveIfAbsent(AgentVersion version) {
        try {
            if (mapper.insert(toDataObject(version)) != 1) {
                throw new IllegalStateException("agent version was not inserted");
            }
            return SaveOutcome.SAVED;
        } catch (DuplicateKeyException conflict) {
            return switch (constraintName(conflict)) {
                case "uq_agent_version_label" -> SaveOutcome.VERSION_EXISTS;
                case "uq_agent_version_digest" -> SaveOutcome.DIGEST_EXISTS;
                default -> throw conflict;
            };
        }
    }

    @Override
    public Optional<AgentVersion> findById(UUID id) {
        return Optional.ofNullable(mapper.selectById(id)).map(this::toDomain);
    }

    @Override
    public Optional<AgentVersion> findByAgentIdAndVersion(UUID agentId, String version) {
        return Optional.ofNullable(mapper.selectOne(new LambdaQueryWrapper<AgentVersionDataObject>()
                .eq(AgentVersionDataObject::getAgentId, agentId)
                .eq(AgentVersionDataObject::getVersion, version))).map(this::toDomain);
    }

    @Override
    public List<AgentVersion> listByAgentId(UUID agentId) {
        return mapper.selectList(new LambdaQueryWrapper<AgentVersionDataObject>()
                .eq(AgentVersionDataObject::getAgentId, agentId)
                .orderByDesc(AgentVersionDataObject::getCreatedAt)
                .orderByDesc(AgentVersionDataObject::getId))
                .stream().map(this::toDomain).toList();
    }

    private AgentVersionDataObject toDataObject(AgentVersion version) {
        AgentVersionDataObject data = new AgentVersionDataObject();
        data.setId(version.id());
        data.setAgentId(version.agentId());
        data.setVersion(version.version());
        data.setArtifactUri(version.artifactUri().toString());
        data.setDigest(version.digest());
        try {
            var manifest = objectMapper.readTree(version.manifestJson());
            if (!manifest.isObject()) {
                throw new IllegalArgumentException("manifestJson must be a JSON object");
            }
            data.setManifest(manifest);
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException("manifestJson must be valid JSON", exception);
        }
        data.setCreatedAt(version.createdAt().atOffset(ZoneOffset.UTC));
        return data;
    }

    private AgentVersion toDomain(AgentVersionDataObject data) {
        return new AgentVersion(data.getId(), data.getAgentId(), data.getVersion(),
                URI.create(data.getArtifactUri()), data.getDigest(), data.getManifest().toString(),
                data.getCreatedAt().toInstant());
    }

    private String constraintName(DuplicateKeyException conflict) {
        Throwable cause = conflict;
        while (cause != null) {
            if (cause instanceof PSQLException postgres
                    && postgres.getServerErrorMessage() != null) {
                return postgres.getServerErrorMessage().getConstraint();
            }
            cause = cause.getCause();
        }
        return null;
    }
}
