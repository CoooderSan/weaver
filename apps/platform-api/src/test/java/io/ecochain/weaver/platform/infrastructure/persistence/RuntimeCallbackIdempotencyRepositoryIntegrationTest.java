package io.ecochain.weaver.platform.infrastructure.persistence;

import io.ecochain.weaver.platform.application.RuntimeCallbackIdempotencyRepository;
import io.ecochain.weaver.platform.application.RuntimeCallbackIdempotencyRepository.Claim;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Testcontainers(disabledWithoutDocker = true)
class RuntimeCallbackIdempotencyRepositoryIntegrationTest {
    private static final String SAME_HASH = "sha256:" + "a".repeat(64);
    private static final String OTHER_HASH = "sha256:" + "b".repeat(64);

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
    @Autowired RuntimeCallbackIdempotencyRepository repository;
    @Autowired PlatformTransactionManager transactionManager;

    private UUID runId;

    @BeforeEach
    void seedRun() {
        jdbc.execute("TRUNCATE agent_definition, runtime_registration, deployment CASCADE");

        UUID agentId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        UUID runtimeId = UUID.randomUUID();
        UUID deploymentId = UUID.randomUUID();
        UUID revisionId = UUID.randomUUID();
        runId = UUID.randomUUID();

        jdbc.update("INSERT INTO agent_definition VALUES (?, ?, '', 'test', now(), now())",
                agentId, "callback-agent-" + agentId);
        jdbc.update("INSERT INTO agent_version VALUES (?, ?, '1', 'oci://test', ?, '{}', now())",
                versionId, agentId, SAME_HASH);
        jdbc.update("""
                INSERT INTO runtime_registration
                  VALUES (?, ?, '1', 'http://127.0.0.1:1', '[]', '{}', 'healthy', NULL, now(), now())
                """, runtimeId, "callback-runtime-" + runtimeId);
        jdbc.update("INSERT INTO deployment(id, name, created_at, updated_at) VALUES (?, ?, now(), now())",
                deploymentId, "callback-deployment-" + deploymentId);
        jdbc.update("INSERT INTO deployment_revision VALUES (?, ?, 1, ?, ?, '{}', now())",
                revisionId, deploymentId, versionId, runtimeId);
        jdbc.update("""
                INSERT INTO platform_run
                  (id, deployment_revision_id, agent_version_id, runtime_id, status, input,
                   idempotency_scope, idempotency_key, request_hash, created_at, updated_at)
                VALUES (?, ?, ?, ?, 'RUNNING', '{}', 'callback-race-test', ?, ?, now(), now())
                """, runId, revisionId, versionId, runtimeId, runId.toString(), "0".repeat(64));
    }

    @Test
    void concurrentClaimsWithSameHashHaveExactlyOneNewAndAllOthersReplay() throws Exception {
        int workers = 8;
        CyclicBarrier start = new CyclicBarrier(workers);
        List<Future<Claim>> claims = new ArrayList<>();

        try (ExecutorService executor = Executors.newFixedThreadPool(workers)) {
            for (int index = 0; index < workers; index++) {
                claims.add(executor.submit(claim(start, "events", "same-request", SAME_HASH)));
            }

            List<Claim> results = new ArrayList<>();
            for (Future<Claim> claim : claims) results.add(claim.get(15, TimeUnit.SECONDS));

            assertThat(results).containsOnly(Claim.NEW, Claim.REPLAY);
            assertThat(results).filteredOn(Claim.NEW::equals).hasSize(1);
            assertThat(results).filteredOn(Claim.REPLAY::equals).hasSize(workers - 1);
        }

        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM runtime_callback_command
                WHERE run_id=? AND operation='events' AND idempotency_key='same-request'
                """, Integer.class, runId)).isOne();
        assertThat(storedHash("events", "same-request")).isEqualTo(SAME_HASH);
    }

    @Test
    void concurrentClaimsWithDifferentHashesHaveOneNewAndOneConflictAndPreserveWinner() throws Exception {
        CyclicBarrier start = new CyclicBarrier(2);

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<Attempt> first = executor.submit(attempt(start, "result", "different-request", SAME_HASH));
            Future<Attempt> second = executor.submit(attempt(start, "result", "different-request", OTHER_HASH));
            List<Attempt> results = List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS));

            assertThat(results).extracting(Attempt::claim).containsExactlyInAnyOrder(Claim.NEW, Claim.CONFLICT);
            String winnerHash = results.stream()
                    .filter(result -> result.claim() == Claim.NEW)
                    .map(Attempt::hash)
                    .findFirst()
                    .orElseThrow();
            assertThat(storedHash("result", "different-request")).isEqualTo(winnerHash);
        }

        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM runtime_callback_command
                WHERE run_id=? AND operation='result' AND idempotency_key='different-request'
                """, Integer.class, runId)).isOne();
    }

    private Callable<Claim> claim(CyclicBarrier start, String operation, String key, String hash) {
        return () -> transaction().execute(ignored -> {
            await(start);
            return repository.claim(runId, operation, key, hash);
        });
    }

    private Callable<Attempt> attempt(CyclicBarrier start, String operation, String key, String hash) {
        return () -> new Attempt(hash, claim(start, operation, key, hash).call());
    }

    private TransactionTemplate transaction() {
        return new TransactionTemplate(transactionManager);
    }

    private String storedHash(String operation, String key) {
        return jdbc.queryForObject("""
                SELECT request_hash FROM runtime_callback_command
                WHERE run_id=? AND operation=? AND idempotency_key=?
                """, String.class, runId, operation, key);
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(5, TimeUnit.SECONDS);
        } catch (Exception error) {
            throw new IllegalStateException("concurrent callback claims did not reach the start barrier", error);
        }
    }

    private record Attempt(String hash, Claim claim) {}
}
