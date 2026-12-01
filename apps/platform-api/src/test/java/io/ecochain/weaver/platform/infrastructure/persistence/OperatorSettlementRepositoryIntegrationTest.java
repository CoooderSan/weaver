package io.ecochain.weaver.platform.infrastructure.persistence;

import io.ecochain.weaver.platform.application.runtime.OperatorSettlement;
import io.ecochain.weaver.platform.domain.model.Run;
import io.ecochain.weaver.platform.domain.repository.RunRepository;
import io.ecochain.weaver.platform.domain.repository.PlatformRepository;
import io.ecochain.weaver.platform.infrastructure.persistence.repository.JdbcOperatorSettlementRepository;
import io.ecochain.weaver.platform.infrastructure.persistence.repository.JdbcRuntimeAdmissionGate;
import io.ecochain.weaver.platform.infrastructure.persistence.repository.JdbcPiRuntimeRecoveryRepository;
import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryPort;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.postgresql.ds.PGSimpleDataSource;

import java.time.Duration;
import java.time.Instant;
import java.sql.Timestamp;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@Testcontainers(disabledWithoutDocker = true)
class OperatorSettlementRepositoryIntegrationTest {
    private static final Instant NOW = Instant.parse("2026-09-29T02:00:00Z");
    private static final String DIGEST = "sha256:" + "a".repeat(64);
    private static final String OTHER_DIGEST = "sha256:" + "b".repeat(64);
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            ;
    @DynamicPropertySource static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired RunRepository runs;
    @Autowired PlatformRepository platform;
    @Autowired JdbcOperatorSettlementRepository settlements;
    @Autowired JdbcRuntimeAdmissionGate admission;
    @Autowired JdbcPiRuntimeRecoveryRepository recovery;
    UUID runtime;
    UUID version;
    UUID revision;

    @BeforeEach void seed() {
        UUID agent = UUID.randomUUID();
        UUID deployment = UUID.randomUUID();
        runtime = UUID.randomUUID();
        version = UUID.randomUUID();
        revision = UUID.randomUUID();
        jdbc.update("INSERT INTO agent_definition VALUES (?,?,'','test',now(),now())", agent, agent.toString());
        jdbc.update("INSERT INTO agent_version VALUES (?,?,'1','oci://test',?,'{}',now())", version, agent, DIGEST);
        jdbc.update("INSERT INTO runtime_registration VALUES (?,?,'1','http://127.0.0.1:43210','[]','{}','healthy',NULL,now(),now())", runtime, runtime.toString());
        jdbc.update("INSERT INTO deployment(id,name,created_at,updated_at) VALUES (?,?,now(),now())", deployment, deployment.toString());
        jdbc.update("INSERT INTO deployment_revision VALUES (?,?,1,?,?,'{}',now())", revision, deployment, version, runtime);
    }

    @Test void exactRetryReturnsSameReceiptAndConflictingDecisionFailsClosed() {
        UUID run = dispatchingRun();
        var request = request("same-key", run, 1, DIGEST, OperatorSettlement.Decision.RELEASED);
        assertThat(settlements.settle(request)).isEqualTo(settlements.settle(request));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM runtime_operator_settlement WHERE run_id=?", Integer.class, run)).isOne();
        assertThat(jdbc.queryForObject("SELECT state FROM runtime_dispatch_capability WHERE run_id=?", String.class, run))
                .isEqualTo("RELEASED");
        var conflict = request("same-key", run, 1, DIGEST, OperatorSettlement.Decision.SETTLED);
        assertThatThrownBy(() -> settlements.settle(conflict)).isInstanceOf(IllegalStateException.class)
                .hasMessage("settlement-idempotency-conflict");
    }

    @Test void concurrentExactRetryReturnsOneReceiptWithoutAbortingTransaction() throws Exception {
        UUID run = dispatchingRun();
        var request = request("concurrent", run, 1, DIGEST, OperatorSettlement.Decision.RELEASED);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var gate = new CountDownLatch(1);
            var first = executor.submit(() -> { gate.await(5, TimeUnit.SECONDS); return settlements.settle(request); });
            var second = executor.submit(() -> { gate.await(5, TimeUnit.SECONDS); return settlements.settle(request); });
            gate.countDown();
            assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(second.get(10, TimeUnit.SECONDS));
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM runtime_operator_settlement WHERE run_id=?", Integer.class, run)).isOne();
    }

    @Test void staleFenceFailsClosedAndReleasedDoesNotCreateExecutionOutcome() {
        UUID run = dispatchingRun();
        assertThatThrownBy(() -> settlements.settle(request("stale", run, 2, DIGEST,
                OperatorSettlement.Decision.RELEASED))).isInstanceOf(IllegalStateException.class)
                .hasMessage("settlement-fence-conflict");
        settlements.settle(request("release", run, 1, DIGEST, OperatorSettlement.Decision.RELEASED));
        assertThat(jdbc.queryForObject("SELECT result IS NULL FROM platform_run WHERE id=?", Boolean.class, run)).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM run_result WHERE run_id=?", Integer.class, run)).isZero();
    }

    @Test void settledRequiresAcceptedTerminalEvidenceWithExactDigest() {
        UUID run = dispatchingRun();
        assertThatThrownBy(() -> settlements.settle(request("missing", run, 1, DIGEST,
                OperatorSettlement.Decision.SETTLED))).isInstanceOf(IllegalStateException.class)
                .hasMessage("settlement-terminal-evidence-missing");
        terminalEvidence(run, DIGEST);
        assertThatThrownBy(() -> settlements.settle(request("wrong-digest", run, 1, OTHER_DIGEST,
                OperatorSettlement.Decision.SETTLED))).isInstanceOf(IllegalStateException.class)
                .hasMessage("settlement-terminal-evidence-missing");
        assertThatThrownBy(() -> settlements.settle(request("unprojected", run, 1, DIGEST,
                OperatorSettlement.Decision.SETTLED))).isInstanceOf(IllegalStateException.class)
                .hasMessage("settlement-terminal-projection-missing");
        projectTerminalEvidence(run);
        assertThat(settlements.settle(request("accepted", run, 1, DIGEST,
                OperatorSettlement.Decision.SETTLED)).decision()).isEqualTo(OperatorSettlement.Decision.SETTLED);
        assertThat(jdbc.queryForObject("SELECT state FROM runtime_dispatch_capability WHERE run_id=?", String.class, run))
                .isEqualTo("SETTLED");
    }

    @Test void releasedCapabilityCanReacquireAndSettleAsNewGeneration() {
        UUID run = dispatchingRun();
        settlements.settle(request("release-generation", run, 1, DIGEST, OperatorSettlement.Decision.RELEASED));
        assertThat(admission.acquire(runtime, run, 1)).isPresent();
        terminalEvidence(run, DIGEST);
        projectTerminalEvidence(run);
        assertThat(settlements.settle(request("settle-generation", run, 1, DIGEST,
                OperatorSettlement.Decision.SETTLED)).decision()).isEqualTo(OperatorSettlement.Decision.SETTLED);
        assertThat(jdbc.queryForObject("SELECT dispatch_generation FROM runtime_dispatch_capability WHERE run_id=?",
                Long.class, run)).isEqualTo(2L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM runtime_operator_settlement WHERE run_id=?",
                Integer.class, run)).isEqualTo(2);
    }

    @Test void settledAcceptsProjectedFailedTerminalEvidence() {
        UUID run = dispatchingRun();
        terminalEvidence(run, DIGEST, RuntimeRecoveryPort.TerminalSignal.FAILED);
        projectTerminalEvidence(run, RuntimeRecoveryPort.TerminalSignal.FAILED);
        assertThat(settlements.settle(request("settled-failed", run, 1, DIGEST,
                OperatorSettlement.Decision.SETTLED)).decision()).isEqualTo(OperatorSettlement.Decision.SETTLED);
    }

    @Test void settledAcceptsProjectedAbortedTerminalEvidenceWhenCancellationWasRequested() {
        UUID run = dispatchingRun();
        assertThat(platform.requestCancellation(run, NOW, "operator requested cancellation")).isTrue();
        terminalEvidence(run, DIGEST, RuntimeRecoveryPort.TerminalSignal.ABORTED);
        projectTerminalEvidence(run, RuntimeRecoveryPort.TerminalSignal.ABORTED);
        assertThat(settlements.settle(request("settled-aborted", run, 1, DIGEST,
                OperatorSettlement.Decision.SETTLED)).decision()).isEqualTo(OperatorSettlement.Decision.SETTLED);
    }

    @Test void settledAcceptsProjectedAbortedTerminalEvidenceAsFailureWithoutCancellation() {
        UUID run = dispatchingRun();
        terminalEvidence(run, DIGEST, RuntimeRecoveryPort.TerminalSignal.ABORTED);
        projectTerminalEvidence(run, RuntimeRecoveryPort.TerminalSignal.ABORTED);
        assertThat(settlements.settle(request("settled-aborted-failed", run, 1, DIGEST,
                OperatorSettlement.Decision.SETTLED)).decision()).isEqualTo(OperatorSettlement.Decision.SETTLED);
    }

    @Test void databaseRejectsSettlementReceiptForWrongDispatchGeneration() {
        UUID run = dispatchingRun();
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO runtime_operator_settlement
                  (idempotency_key,run_id,runtime_id,fencing_token,dispatch_generation,
                   actor,reason,evidence_digest,decision,created_at)
                VALUES (?,?,?,?,?,'operator','wrong generation',?,'RELEASED',?)
                """, "wrong-generation", run, runtime, 1L, 999L, DIGEST,
                Timestamp.from(NOW)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test void v22ToV23UpgradeRejectsLegacySettlementOutsideCapabilityHistory() {
        String schema = "settlement_generation_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(schema).target("22").load().migrate();
        PGSimpleDataSource source = new PGSimpleDataSource();
        source.setURL(POSTGRES.getJdbcUrl());
        source.setCurrentSchema(schema);
        source.setUser(POSTGRES.getUsername());
        source.setPassword(POSTGRES.getPassword());
        JdbcTemplate legacy = new JdbcTemplate(source);
        UUID legacyRuntime = UUID.randomUUID();
        UUID agent = UUID.randomUUID();
        UUID legacyVersion = UUID.randomUUID();
        UUID deployment = UUID.randomUUID();
        UUID revision = UUID.randomUUID();
        UUID run = UUID.randomUUID();
        legacy.update("INSERT INTO agent_definition VALUES (?,?,'','legacy',now(),now())", agent, agent.toString());
        legacy.update("INSERT INTO agent_version VALUES (?,?,'1','oci://legacy',?,'{}',now())",
                legacyVersion, agent, DIGEST);
        legacy.update("INSERT INTO runtime_registration VALUES (?,?,'1','http://127.0.0.1:43210','[]','{}','healthy',NULL,now(),now())",
                legacyRuntime, legacyRuntime.toString());
        legacy.update("INSERT INTO deployment(id,name,created_at,updated_at) VALUES (?,?,now(),now())", deployment, deployment.toString());
        legacy.update("INSERT INTO deployment_revision VALUES (?,?,1,?,?,'{}',now())",
                revision, deployment, legacyVersion, legacyRuntime);
        legacy.update("INSERT INTO platform_run(id,deployment_revision_id,agent_version_id,runtime_id,status,input,idempotency_scope,idempotency_key,request_hash,created_at,updated_at) VALUES(?,?,?,?, 'DISPATCHING','{}','legacy',?, ?,now(),now())",
                run, revision, legacyVersion, legacyRuntime, run.toString(), "a".repeat(64));
        legacy.update("INSERT INTO runtime_dispatch_capability(runtime_id,run_id,run_fencing_token,admission_fencing_token,state,acquired_at,dispatch_generation) VALUES(?,?,1,0,'UNKNOWN',now(),2)",
                legacyRuntime, run);
        legacy.update("INSERT INTO runtime_operator_settlement(idempotency_key,run_id,runtime_id,fencing_token,dispatch_generation,actor,reason,evidence_digest,decision,created_at) VALUES(?,?,?,1,999,'operator','legacy',?,'RELEASED',now())",
                "legacy-generation", run, legacyRuntime, DIGEST);

        assertThatThrownBy(() -> Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(schema).target("23").load().migrate())
                .hasMessageContaining("generation outside capability history");
    }

    private UUID dispatchingRun() {
        UUID run = UUID.randomUUID();
        runs.createIdempotently(new Run(run, revision, version, runtime, "{}", NOW), "operator-settlement", run.toString());
        assertThat(runs.claimDispatchable(run, "operator-settlement", Duration.ofSeconds(30), NOW)).isPresent();
        assertThat(admission.acquire(runtime, run, 1)).isPresent();
        return run;
    }

    private void terminalEvidence(UUID run, String digest) {
        terminalEvidence(run, digest, RuntimeRecoveryPort.TerminalSignal.COMPLETED);
    }

    private void terminalEvidence(UUID run, String digest, RuntimeRecoveryPort.TerminalSignal signal) {
        var capability = jdbc.queryForMap("SELECT run_fencing_token,admission_fencing_token,dispatch_generation FROM runtime_dispatch_capability WHERE run_id=?", run);
        jdbc.update("""
                INSERT INTO runtime_execution_recovery
                  (run_id,runtime_id,execution_id,execution_accepted,terminal_signal,observed_at,completed_at,
                   evidence_digest,observed_cursor,provider_state_version,state_version,updated_at,
                   run_fencing_token,admission_fencing_token,dispatch_generation)
                VALUES (?,?,?,true,?,?,?,?,0,1,0,?,?,?,?)
                """, run, runtime, "execution-" + run, signal.name(), Timestamp.from(NOW), Timestamp.from(NOW), digest, Timestamp.from(NOW),
                capability.get("run_fencing_token"), capability.get("admission_fencing_token"), capability.get("dispatch_generation"));
    }

    private void projectTerminalEvidence(UUID run) {
        projectTerminalEvidence(run, RuntimeRecoveryPort.TerminalSignal.COMPLETED);
    }

    private void projectTerminalEvidence(UUID run, RuntimeRecoveryPort.TerminalSignal signal) {
        String executionId = "execution-" + run;
        assertThat(recovery.bindRecoveredExecution(run, runtime, executionId, NOW)).isTrue();
        assertThat(recovery.settleRecoveredExecution(run, runtime, executionId,
                signal, NOW, NOW)).isTrue();
    }

    private OperatorSettlement.Request request(String key, UUID run, long fence, String digest,
                                                OperatorSettlement.Decision decision) {
        return new OperatorSettlement.Request(key, run, runtime, fence, "operator", "uncertain dispatch",
                digest, decision, NOW.plusSeconds(1));
    }
}
