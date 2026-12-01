package io.ecochain.weaver.platform.application;

import io.ecochain.weaver.platform.domain.model.Run;
import io.ecochain.weaver.platform.domain.repository.AuditRepository;
import io.ecochain.weaver.platform.domain.repository.RunRepository;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RunApplicationService {
    private final RunRepository runs;
    private final AuditRepository audits;
    private final Clock clock;

    public RunApplicationService(RunRepository runs, AuditRepository audits, Clock clock) {
        this.runs = runs;
        this.audits = audits;
        this.clock = clock;
    }

    @Transactional
    public RunRepository.CreationResult create(UUID runId, UUID deploymentRevisionId,
                                                UUID agentVersionId, UUID runtimeId,
                                                String inputJson, String actor,
                                                String idempotencyScope, String idempotencyKey) {
        Instant now = Instant.now(clock);
        RunRepository.CreationResult result = runs.createIdempotently(
                new Run(runId, deploymentRevisionId, agentVersionId, runtimeId, inputJson, now),
                idempotencyScope, idempotencyKey);
        if (result.created()) {
            audits.append(UUID.randomUUID(), actor, "run.created", "run", runId.toString(), "{}", now);
        }
        return result;
    }
}
