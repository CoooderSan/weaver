package io.ecochain.weaver.platform.infrastructure.persistence;

import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryPort;
import io.ecochain.weaver.platform.domain.model.Run;
import io.ecochain.weaver.platform.domain.repository.RunRepository;
import io.ecochain.weaver.platform.infrastructure.persistence.repository.JdbcPiRuntimeRecoveryRepository;
import io.ecochain.weaver.platform.infrastructure.persistence.repository.JdbcRuntimeAdmissionGate;
import io.ecochain.weaver.platform.infrastructure.persistence.repository.JdbcPlatformRepository;
import io.ecochain.weaver.platform.application.runtime.RuntimeAdmissionGate;
import io.ecochain.weaver.platform.application.runtime.OperatorSettlement;
import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryPort;
import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryProvider;
import io.ecochain.weaver.platform.infrastructure.runtime.RuntimeRecoveryWorker;
import io.ecochain.weaver.platform.infrastructure.runtime.pi.PiRuntimeRecoveryProjection;
import io.ecochain.weaver.platform.infrastructure.persistence.repository.JdbcOperatorSettlementRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@Testcontainers(disabledWithoutDocker = true)
class PiRuntimeRecoveryDurabilityIntegrationTest {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            ;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired RunRepository runs;
    @Autowired JdbcPiRuntimeRecoveryRepository recovery;
    @Autowired JdbcRuntimeAdmissionGate admission;
    @Autowired JdbcPlatformRepository platform;
    @Autowired JdbcOperatorSettlementRepository settlements;

    private UUID runtime;
    private UUID version;
    private UUID revision;
    private static final String AGENT_DIGEST = "sha256:" + "a".repeat(64);
    private static final String FIRST_EVIDENCE = "sha256:" + "b".repeat(64);
    private static final String CONFLICTING_EVIDENCE = "sha256:" + "c".repeat(64);
    private static final Instant OBSERVED = Instant.parse("2026-09-29T00:00:00Z");

    @BeforeEach
    void seed() {
        UUID agent = UUID.randomUUID();
        UUID deployment = UUID.randomUUID();
        runtime = UUID.randomUUID();
        version = UUID.randomUUID();
        revision = UUID.randomUUID();
        jdbc.update("INSERT INTO agent_definition VALUES (?,?,'','test',now(),now())", agent, agent.toString());
        jdbc.update("INSERT INTO agent_version VALUES (?,?,'1','oci://test',?,'{}',now())", version, agent, AGENT_DIGEST);
        jdbc.update("INSERT INTO runtime_registration VALUES (?,?,'1','http://127.0.0.1:43210','[]','{}','healthy',NULL,now(),now())", runtime, runtime.toString());
        jdbc.update("INSERT INTO deployment(id,name,created_at,updated_at) VALUES (?,?,now(),now())", deployment, deployment.toString());
        jdbc.update("INSERT INTO deployment_revision VALUES (?,?,1,?,?,'{}',now())", revision, deployment, version, runtime);
    }

    @Test
    void restartKeepsMonotonicEvidenceAndExactRetriesAreIdempotent() {
        UUID runId = dispatchingRun();
        String executionId = "pi-restart-1";
        RuntimeRecoveryPort.RecoveryResult accepted = observation(runId, executionId, true,
                RuntimeRecoveryPort.TerminalSignal.NONE, FIRST_EVIDENCE, null, 4, 7);
        assertThat(recovery.recordRecoveryEvidence(accepted, OBSERVED)).isTrue();

        JdbcPiRuntimeRecoveryRepository restarted = new JdbcPiRuntimeRecoveryRepository(jdbc);
        assertThat(restarted.recordRecoveryEvidence(accepted, OBSERVED.plusSeconds(1))).isTrue();
        RuntimeRecoveryPort.RecoveryResult stale = observation(runId, executionId, true,
                RuntimeRecoveryPort.TerminalSignal.NONE, CONFLICTING_EVIDENCE, "may-have-run", 5, 6);
        assertThat(restarted.recordRecoveryEvidence(stale, OBSERVED.plusSeconds(2))).isFalse();
        assertThat(jdbc.queryForObject("SELECT evidence_digest FROM runtime_execution_recovery WHERE run_id=?",
                String.class, runId)).isEqualTo(FIRST_EVIDENCE);
        assertThat(jdbc.queryForObject("SELECT provider_state_version FROM runtime_execution_recovery WHERE run_id=?",
                Long.class, runId)).isEqualTo(7L);
    }

    @Test
    void unknownAndAmbiguousEvidenceNeverBlindlySettleOrReplay() {
        UUID unknownRun = dispatchingRun();
        RuntimeRecoveryPort.RecoveryResult unknown = observation(unknownRun, "pi-unknown", false,
                RuntimeRecoveryPort.TerminalSignal.NONE, FIRST_EVIDENCE, "may-have-run", 1, 1);
        assertThat(recovery.recordRecoveryEvidence(unknown, OBSERVED)).isTrue();
        assertThat(recovery.bindRecoveredExecution(unknownRun, runtime, "pi-unknown", OBSERVED)).isFalse();
        assertThat(status(unknownRun)).isEqualTo("DISPATCHING");

        UUID ambiguousRun = dispatchingRun();
        RuntimeRecoveryPort.RecoveryResult ambiguous = observation(ambiguousRun, "pi-ambiguous", true,
                RuntimeRecoveryPort.TerminalSignal.AMBIGUOUS, FIRST_EVIDENCE, "durability", 2, 2);
        assertThat(recovery.recordRecoveryEvidence(ambiguous, OBSERVED)).isTrue();
        assertThat(recovery.bindRecoveredExecution(ambiguousRun, runtime, "pi-ambiguous", OBSERVED)).isTrue();
        assertThat(recovery.settleRecoveredExecution(ambiguousRun, runtime, "pi-ambiguous",
                RuntimeRecoveryPort.TerminalSignal.AMBIGUOUS, OBSERVED, OBSERVED)).isFalse();
        assertThat(status(ambiguousRun)).isEqualTo("RUNNING");
    }

    @Test
    void workerRestartProjectsAmbiguousThenSettlesTerminalObservation() {
        UUID runId = dispatchingRun();
        String executionId = "pi-worker-restart";
        RuntimeRecoveryPort.RecoveryResult ambiguous = observation(runId, executionId, true,
                RuntimeRecoveryPort.TerminalSignal.AMBIGUOUS, FIRST_EVIDENCE,
                "durability", 1, 1);
        assertThat(recovery.recordRecoveryEvidence(ambiguous, OBSERVED)).isTrue();
        assertThat(recovery.bindRecoveredExecution(runId, runtime, executionId, OBSERVED)).isTrue();
        assertThat(status(runId)).isEqualTo("RUNNING");
        RuntimeRecoveryPort provider = new RuntimeRecoveryPort() {
            @Override
            public List<UUID> recoveryCandidates(int limit) {
                return List.of(runId);
            }

            @Override
            public RecoveryResult recover(UUID candidate) {
                return observation(candidate, executionId, true, TerminalSignal.COMPLETED,
                        CONFLICTING_EVIDENCE, null, 2, 2);
            }
        };
        RuntimeRecoveryProvider paired = new RuntimeRecoveryProvider("pi", provider,
                new PiRuntimeRecoveryProjection(platform, recovery));

        // The durable ambiguous observation was written before the provider
        // process restarted; a fresh worker now reconciles the terminal fact.
        new RuntimeRecoveryWorker(List.of(paired), java.time.Clock.fixed(
                OBSERVED.plusSeconds(2), java.time.ZoneOffset.UTC), 4).recover();
        assertThat(status(runId)).isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM run_result WHERE run_id=?",
                Integer.class, runId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT execution_id FROM platform_run WHERE id=?",
                String.class, runId)).isEqualTo(executionId);
        long fencingToken = jdbc.queryForObject("SELECT fencing_token FROM platform_run WHERE id=?",
                Long.class, runId);
        OperatorSettlement.Request settlement = new OperatorSettlement.Request(
                "worker-restart-settlement", runId, runtime, fencingToken, "operator",
                "confirm provider terminal observation", CONFLICTING_EVIDENCE,
                OperatorSettlement.Decision.SETTLED, OBSERVED.plusSeconds(3));
        assertThat(settlements.settle(settlement).decision()).isEqualTo(OperatorSettlement.Decision.SETTLED);
        assertThat(settlements.settle(settlement).idempotencyKey()).isEqualTo("worker-restart-settlement");
    }

    @Test
    void terminalEvidenceCannotRollBackToAConflictingOutcome() {
        UUID runId = dispatchingRun();
        String executionId = "pi-terminal";
        RuntimeRecoveryPort.RecoveryResult completed = observation(runId, executionId, true,
                RuntimeRecoveryPort.TerminalSignal.COMPLETED, FIRST_EVIDENCE, null, 3, 3);
        assertThat(recovery.recordRecoveryEvidence(completed, OBSERVED)).isTrue();
        assertThat(recovery.bindRecoveredExecution(runId, runtime, executionId, OBSERVED)).isTrue();
        assertThat(recovery.settleRecoveredExecution(runId, runtime, executionId,
                RuntimeRecoveryPort.TerminalSignal.COMPLETED, OBSERVED, OBSERVED)).isTrue();
        assertThat(status(runId)).isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM run_result WHERE run_id=?", Integer.class, runId))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT result->>'recovered' FROM platform_run WHERE id=?",
                String.class, runId)).isEqualTo("true");
        assertThat(recovery.settleRecoveredExecution(runId, runtime, executionId,
                RuntimeRecoveryPort.TerminalSignal.COMPLETED, OBSERVED, OBSERVED)).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM run_result WHERE run_id=?", Integer.class, runId))
                .isEqualTo(1);

        RuntimeRecoveryPort.RecoveryResult rollback = observation(runId, executionId, true,
                RuntimeRecoveryPort.TerminalSignal.FAILED, CONFLICTING_EVIDENCE, null, 4, 4);
        assertThat(recovery.recordRecoveryEvidence(rollback, OBSERVED.plusSeconds(1))).isFalse();
        assertThat(status(runId)).isEqualTo("SUCCEEDED");
    }

    @Test
    void databaseGuardRejectsProviderVersionDowngradeOutsideRepository() {
        UUID runId = dispatchingRun();
        RuntimeRecoveryPort.RecoveryResult accepted = observation(runId, "pi-provider-fence", true,
                RuntimeRecoveryPort.TerminalSignal.NONE, FIRST_EVIDENCE, null, 3, 7);
        assertThat(recovery.recordRecoveryEvidence(accepted, OBSERVED)).isTrue();

        assertThatThrownBy(() -> jdbc.update("""
                UPDATE runtime_execution_recovery
                   SET provider_state_version=0, state_version=state_version+1
                 WHERE run_id=?
                """, runId))
                .hasMessageContaining("runtime recovery provider version cannot regress");
    }

    @Test
    void legacyZeroProviderVersionCanBeUpgradedOnceByProviderObservation() {
        UUID runId = dispatchingRun();
        RuntimeRecoveryPort.RecoveryResult legacy = observation(runId, "pi-legacy", true,
                RuntimeRecoveryPort.TerminalSignal.NONE, FIRST_EVIDENCE, null, 3, 0);
        assertThat(recovery.recordRecoveryEvidence(legacy, OBSERVED)).isTrue();

        RuntimeRecoveryPort.RecoveryResult upgraded = observation(runId, "pi-legacy", true,
                RuntimeRecoveryPort.TerminalSignal.NONE, CONFLICTING_EVIDENCE, null, 4, 2);
        assertThat(recovery.recordRecoveryEvidence(upgraded, OBSERVED.plusSeconds(1))).isTrue();
        assertThat(jdbc.queryForObject("SELECT provider_state_version FROM runtime_execution_recovery WHERE run_id=?",
                Long.class, runId)).isEqualTo(2L);
    }

    @Test
    void reusingAnExecutionIdentityAcrossRunsFailsClosed() {
        UUID firstRun = dispatchingRun();
        UUID secondRun = dispatchingRun();
        RuntimeRecoveryPort.RecoveryResult first = observation(firstRun, "pi-shared", true,
                RuntimeRecoveryPort.TerminalSignal.NONE, FIRST_EVIDENCE, null, 1, 9);
        RuntimeRecoveryPort.RecoveryResult reused = observation(secondRun, "pi-shared", true,
                RuntimeRecoveryPort.TerminalSignal.NONE, CONFLICTING_EVIDENCE, null, 2, 10);

        assertThat(recovery.recordRecoveryEvidence(first, OBSERVED)).isTrue();
        assertThat(recovery.recordRecoveryEvidence(reused, OBSERVED.plusSeconds(1))).isFalse();
        assertThat(jdbc.queryForObject("SELECT run_id FROM runtime_execution_recovery WHERE runtime_id=? AND execution_id=?",
                UUID.class, runtime, "pi-shared")).isEqualTo(firstRun);
    }

    @Test
    void higherProviderVersionWinsAConcurrentRaceAgainstLowerVersion() throws Exception {
        UUID runId = dispatchingRun();
        RuntimeRecoveryPort.RecoveryResult high = new RuntimeRecoveryPort.RecoveryResult(runId, runtime,
                "pi-version-race", true, RuntimeRecoveryPort.TerminalSignal.NONE, OBSERVED.plusSeconds(30),
                FIRST_EVIDENCE, null, 5, 11);
        RuntimeRecoveryPort.RecoveryResult low = observation(runId, "pi-version-race", true,
                RuntimeRecoveryPort.TerminalSignal.NONE, CONFLICTING_EVIDENCE, null, 4, 10);

        CountDownLatch start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var highResult = workers.submit(() -> {
                start.await();
                return recovery.recordRecoveryEvidence(high, OBSERVED);
            });
            var lowResult = workers.submit(() -> {
                start.await();
                return recovery.recordRecoveryEvidence(low, OBSERVED.plusSeconds(30));
            });
            start.countDown();

            assertThat(highResult.get()).isTrue();
            assertThat(lowResult.get()).isIn(true, false);
        }
        assertThat(jdbc.queryForObject("SELECT provider_state_version FROM runtime_execution_recovery WHERE run_id=?",
                Long.class, runId)).isEqualTo(11L);
        assertThat(jdbc.queryForObject("SELECT evidence_digest FROM runtime_execution_recovery WHERE run_id=?",
                String.class, runId)).isEqualTo(FIRST_EVIDENCE);
    }

    @Test
    void missingCapabilityAndStaleReacquiredGenerationFailClosedWithoutNullEvidence() {
        UUID missing = dispatchingRunWithoutCapability();
        RuntimeRecoveryPort.RecoveryResult unbound = observation(missing, "pi-no-capability", true,
                RuntimeRecoveryPort.TerminalSignal.NONE, FIRST_EVIDENCE, null, 1, 1);
        assertThat(recovery.recordRecoveryEvidence(unbound, OBSERVED)).isFalse();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM runtime_execution_recovery WHERE run_id=?",
                Integer.class, missing)).isZero();

        UUID runId = dispatchingRun();
        RuntimeRecoveryPort.RecoveryResult generationOne = observation(runId, "pi-generation-one", true,
                RuntimeRecoveryPort.TerminalSignal.NONE, FIRST_EVIDENCE, null, 2, 2);
        assertThat(recovery.recordRecoveryEvidence(generationOne, OBSERVED)).isTrue();
        RuntimeAdmissionGate.Capability first = capability(runId);
        admission.settle(first, RuntimeAdmissionGate.Settlement.RETRY_BEFORE_SIDE_EFFECT);
        assertThat(recovery.recordRecoveryEvidence(generationOne, OBSERVED.plusSeconds(1))).isTrue();
        assertThat(admission.acquire(runtime, runId, 1)).isPresent();
        assertThat(recovery.recordRecoveryEvidence(generationOne, OBSERVED.plusSeconds(2))).isFalse();
        assertThat(recovery.bindRecoveredExecution(runId, runtime, "pi-generation-one", OBSERVED)).isFalse();
        assertThat(jdbc.queryForObject("SELECT dispatch_generation FROM runtime_execution_recovery WHERE run_id=?",
                Long.class, runId)).isEqualTo(1L);
    }

    @Test
    void exactEvidenceRetryRemainsIdempotentAfterCapabilitySettles() {
        UUID runId = dispatchingRun();
        RuntimeRecoveryPort.RecoveryResult accepted = observation(runId, "pi-settled-retry", true,
                RuntimeRecoveryPort.TerminalSignal.NONE, FIRST_EVIDENCE, null, 3, 3);
        assertThat(recovery.recordRecoveryEvidence(accepted, OBSERVED)).isTrue();
        admission.settle(capability(runId), RuntimeAdmissionGate.Settlement.ACCEPTED);
        assertThat(recovery.recordRecoveryEvidence(accepted, OBSERVED.plusSeconds(1))).isTrue();

        RuntimeRecoveryPort.RecoveryResult conflict = observation(runId, "pi-settled-retry", true,
                RuntimeRecoveryPort.TerminalSignal.NONE, CONFLICTING_EVIDENCE, null, 3, 3);
        assertThat(recovery.recordRecoveryEvidence(conflict, OBSERVED.plusSeconds(2))).isFalse();
    }

    @Test
    void releaseReacquireRacingEvidenceNeverWritesANullOrMixedFence() throws Exception {
        UUID runId = dispatchingRun();
        RuntimeRecoveryPort.RecoveryResult observed = observation(runId, "pi-generation-race", false,
                RuntimeRecoveryPort.TerminalSignal.NONE, FIRST_EVIDENCE, "may-have-run", 1, 1);
        RuntimeAdmissionGate.Capability first = capability(runId);
        CountDownLatch start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var recorder = workers.submit(() -> {
                start.await();
                return recovery.recordRecoveryEvidence(observed, OBSERVED);
            });
            var reacquirer = workers.submit(() -> {
                start.await();
                admission.settle(first, RuntimeAdmissionGate.Settlement.RETRY_BEFORE_SIDE_EFFECT);
                return admission.acquire(runtime, runId, 1).isPresent();
            });
            start.countDown();
            assertThat(recorder.get()).isIn(true, false);
            assertThat(reacquirer.get()).isTrue();
        }
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM runtime_execution_recovery
                WHERE run_id=? AND run_fencing_token IS NULL
                   OR run_id=? AND admission_fencing_token IS NULL
                   OR run_id=? AND dispatch_generation IS NULL
                """, Integer.class, runId, runId, runId)).isZero();
    }

    @Test
    void onlyExplicitReleaseAllowsANewRunFenceToDispatchAgain() {
        UUID runId = dispatchingRun();
        var first = capability(runId);
        assertThat(admission.acquire(runtime, runId, 2)).isEmpty();
        admission.settle(first, RuntimeAdmissionGate.Settlement.RETRY_BEFORE_SIDE_EFFECT);
        assertThat(runs.claimDispatchable(runId, "retry-owner", Duration.ofSeconds(30), OBSERVED.plusSeconds(31))).isPresent();
        assertThat(admission.acquire(runtime, runId, 2).orElseThrow().dispatchPermitted()).isTrue();
        assertThat(admission.acquire(runtime, runId, 2).orElseThrow().dispatchPermitted()).isFalse();
        assertThat(admission.acquire(runtime, runId, 3)).isEmpty();
    }

    private UUID dispatchingRun() {
        UUID runId = dispatchingRunWithoutCapability();
        assertThat(admission.acquire(runtime, runId, 1)).isPresent();
        return runId;
    }

    private UUID dispatchingRunWithoutCapability() {
        UUID runId = UUID.randomUUID();
        runs.createIdempotently(new Run(runId, revision, version, runtime, "{}", Instant.now()),
                "pi-recovery-test", runId.toString());
        assertThat(runs.claimDispatchable(runId, "pi-recovery-test", Duration.ofSeconds(30), OBSERVED)).isPresent();
        return runId;
    }

    private RuntimeAdmissionGate.Capability capability(UUID runId) {
        var row = jdbc.queryForMap("""
                SELECT run_fencing_token,admission_fencing_token
                FROM runtime_dispatch_capability WHERE run_id=?
                """, runId);
        return new RuntimeAdmissionGate.Capability(runtime, runId,
                ((Number) row.get("run_fencing_token")).longValue(),
                ((Number) row.get("admission_fencing_token")).longValue());
    }

    private RuntimeRecoveryPort.RecoveryResult observation(
            UUID runId, String executionId, boolean accepted, RuntimeRecoveryPort.TerminalSignal signal,
            String digest, String reason, long cursor, long providerVersion) {
        return new RuntimeRecoveryPort.RecoveryResult(runId, runtime, executionId, accepted, signal,
                OBSERVED, digest, reason, cursor, providerVersion);
    }

    private String status(UUID runId) {
        return jdbc.queryForObject("SELECT status FROM platform_run WHERE id=?", String.class, runId);
    }
}
