package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.domain.model.Run;
import io.ecochain.weaver.platform.domain.model.RunStatus;
import io.ecochain.weaver.platform.domain.repository.RunRepository;
import io.ecochain.weaver.platform.infrastructure.json.RunInputJson;
import io.ecochain.weaver.platform.infrastructure.persistence.dataobject.RunDataObject;
import io.ecochain.weaver.platform.infrastructure.persistence.mapper.RunCommandMapper;
import io.ecochain.weaver.platform.infrastructure.persistence.mapper.RunMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class MyBatisRunRepository implements RunRepository {
    private final RunMapper mapper;
    private final RunCommandMapper commands;
    private final ObjectMapper objectMapper;

    public MyBatisRunRepository(RunMapper mapper, RunCommandMapper commands, ObjectMapper objectMapper) {
        this.mapper = mapper;
        this.commands = commands;
        this.objectMapper = objectMapper;
    }

    @Override
    @Transactional
    public CreationResult createIdempotently(Run run, String idempotencyScope, String idempotencyKey) {
        String requestHash = requestHash(run);
        int inserted = commands.insertIdempotently(toDataObject(run), idempotencyScope, idempotencyKey, requestHash);
        RunDataObject stored = commands.selectByIdempotencyKey(idempotencyScope, idempotencyKey);
        if (stored == null) {
            throw new IllegalStateException("idempotent insert did not produce a row");
        }
        if (!requestHash.equals(commands.selectRequestHash(idempotencyScope, idempotencyKey))) {
            throw new IdempotencyConflictException();
        }
        return new CreationResult(toDomain(stored), inserted == 1);
    }

    @Override
    public Optional<Run> findById(UUID runId) {
        return Optional.ofNullable(mapper.selectById(runId)).map(this::toDomain);
    }

    @Override
    public boolean transition(UUID runId, RunStatus expected, RunStatus target,
                              long expectedVersion, Instant now) {
        if (!expected.canTransitionTo(target) || expected == target) {
            return false;
        }
        return commands.transition(runId, expected.name(), target.name(), expectedVersion,
                now.atOffset(ZoneOffset.UTC)) == 1;
    }

    @Override
    @Transactional
    public List<Run> claimDispatchable(String leaseOwner, int limit, Duration leaseDuration, Instant now) {
        if (limit < 1 || limit > 1000) {
            throw new IllegalArgumentException("limit must be between 1 and 1000");
        }
        return commands.claimDispatchable(leaseOwner, limit,
                        now.plus(leaseDuration).atOffset(ZoneOffset.UTC), now.atOffset(ZoneOffset.UTC))
                .stream().map(this::toDomain).toList();
    }

    @Override
    @Transactional
    public Optional<Run> claimDispatchable(UUID runId, String leaseOwner, Duration leaseDuration, Instant now) {
        return Optional.ofNullable(commands.claimDispatchableById(runId, leaseOwner,
                        now.plus(leaseDuration).atOffset(ZoneOffset.UTC), now.atOffset(ZoneOffset.UTC)))
                .map(this::toDomain);
    }

    @Override
    public boolean renewLease(UUID runId, String leaseOwner, long fencingToken,
                              Duration leaseDuration, Instant now) {
        return commands.renewLease(runId, leaseOwner, fencingToken,
                now.plus(leaseDuration).atOffset(ZoneOffset.UTC), now.atOffset(ZoneOffset.UTC)) == 1;
    }

    private RunDataObject toDataObject(Run run) {
        RunDataObject data = new RunDataObject();
        data.setId(run.id());
        data.setDeploymentRevisionId(run.deploymentRevisionId());
        data.setAgentVersionId(run.agentVersionId());
        data.setRuntimeId(run.runtimeId());
        data.setSessionId(run.sessionId());
        data.setStatus(run.status().name());
        try {
            data.setInput(RunInputJson.reader(objectMapper).readTree(run.inputJson()));
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException("inputJson must be valid JSON", exception);
        }
        data.setStateVersion(run.stateVersion());
        data.setCreatedAt(run.createdAt().atOffset(ZoneOffset.UTC));
        data.setUpdatedAt(run.updatedAt().atOffset(ZoneOffset.UTC));
        return data;
    }

    private Run toDomain(RunDataObject data) {
        return new Run(data.getId(), data.getDeploymentRevisionId(), data.getAgentVersionId(),
                data.getRuntimeId(), data.getInput().toString(), RunStatus.valueOf(data.getStatus()),
                data.getSessionId(), data.getStateVersion(), data.getCreatedAt().toInstant(),
                data.getUpdatedAt().toInstant());
    }

    private String requestHash(Run run) {
        String canonical = run.deploymentRevisionId() + "\n" + run.agentVersionId() + "\n"
                + run.runtimeId() + "\n" + run.inputJson();
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("JVM does not provide SHA-256", impossible);
        }
    }
}
