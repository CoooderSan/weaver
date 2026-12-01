package io.ecochain.weaver.platform.application;

import io.ecochain.weaver.platform.domain.model.Run;
import io.ecochain.weaver.platform.domain.repository.AuditRepository;
import io.ecochain.weaver.platform.domain.repository.RunRepository;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class RunApplicationServiceTest {
    @Test
    void auditsOnlyTheFirstIdempotentCreation() {
        InMemoryRuns runs = new InMemoryRuns();
        CountingAudit audits = new CountingAudit();
        RunApplicationService service = new RunApplicationService(runs, audits,
                Clock.fixed(Instant.parse("2026-09-04T00:00:00Z"), ZoneOffset.UTC));
        UUID runId = UUID.randomUUID();
        UUID revisionId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        UUID runtimeId = UUID.randomUUID();

        service.create(runId, revisionId, versionId, runtimeId, "{}", "developer", "developer", "key-1");
        service.create(runId, revisionId, versionId, runtimeId, "{}", "developer", "developer", "key-1");

        assertThat(audits.count).isOne();
    }

    private static final class InMemoryRuns implements RunRepository {
        private Run stored;

        @Override
        public CreationResult createIdempotently(Run run, String scope, String key) {
            if (stored == null) {
                stored = run;
                return new CreationResult(run, true);
            }
            return new CreationResult(stored, false);
        }

        @Override public Optional<Run> findById(UUID runId) { return Optional.ofNullable(stored); }
        @Override public boolean transition(UUID runId, io.ecochain.weaver.platform.domain.model.RunStatus expected,
                                            io.ecochain.weaver.platform.domain.model.RunStatus target,
                                            long version, Instant now) { return false; }
        @Override public List<Run> claimDispatchable(String owner, int limit, Duration duration, Instant now) { return List.of(); }
        @Override public Optional<Run> claimDispatchable(UUID runId, String owner, Duration duration, Instant now) { return Optional.empty(); }
        @Override public boolean renewLease(UUID runId, String owner, long token, Duration duration, Instant now) { return false; }
    }

    private static final class CountingAudit implements AuditRepository {
        private int count;
        @Override
        public void append(UUID id, String actor, String action, String resourceType,
                           String resourceId, String detailsJson, Instant occurredAt) {
            count++;
        }
    }
}
