package io.ecochain.weaver.platform.infrastructure.persistence;

import io.ecochain.weaver.platform.domain.model.RuntimeReadiness.*;
import io.ecochain.weaver.platform.domain.model.RuntimeReadinessDigests;
import io.ecochain.weaver.platform.domain.repository.RuntimeReadinessRepository;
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
class RuntimeReadinessRepositoryIntegrationTest {
    private static final String DIGEST = "sha256:" + "a".repeat(64);
    private static final Instant NOW = Instant.parse("2026-09-24T00:00:00Z");
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            ;
    @DynamicPropertySource static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired RuntimeReadinessRepository repository;
    UUID runtimeId;
    UUID jobId;

    @BeforeEach void seed() {
        jdbc.execute("TRUNCATE runtime_readiness_receipt, runtime_installation_job, runtime_registration CASCADE");
        runtimeId = UUID.randomUUID();
        jobId = UUID.randomUUID();
        jdbc.update("INSERT INTO runtime_registration VALUES (?,?,?,'http://127.0.0.1:1','[]','{}','healthy',NULL,?,?)",
                runtimeId, "readiness-runtime", "1", Timestamp.from(NOW), Timestamp.from(NOW));
        jdbc.update("""
                INSERT INTO runtime_installation_job(id,runtime_id,operation,job_state,expected_generation,
                  manual_action_required,checkpoint,created_at,updated_at)
                VALUES (?,?,'INSTALL','RUNNING',0,false,'{}',?,?)
                """, jobId, runtimeId, Timestamp.from(NOW), Timestamp.from(NOW));
    }

    @Test void concurrentReservationHasOneWinnerAndReplaysTheSameUnknownReceipt() throws Exception {
        Challenge first = challenge(UUID.randomUUID(), Phase.LIVE_ACTIVATION, 0);
        Challenge second = challenge(UUID.randomUUID(), Phase.LIVE_ACTIVATION, 0);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var gate = new CountDownLatch(1);
            var a = executor.submit(() -> { gate.await(5, TimeUnit.SECONDS); return repository.reserve(first); });
            var b = executor.submit(() -> { gate.await(5, TimeUnit.SECONDS); return repository.reserve(second); });
            gate.countDown();
            var left = a.get(10, TimeUnit.SECONDS);
            var right = b.get(10, TimeUnit.SECONDS);
            assertThat(left.created() ^ right.created()).isTrue();
            assertThat(left.receipt()).isEqualTo(right.receipt());
            assertThat(left.receipt().outcome()).isEqualTo(Outcome.UNKNOWN);
            assertThat(left.receipt().reasonCode()).isEqualTo("verification-pending");
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM runtime_readiness_receipt", Integer.class)).isOne();
    }

    @Test void decisionIsCompareAndSetAndRejectsTamperedChallengeDigest() {
        Challenge challenge = challenge(UUID.randomUUID(), Phase.RESTART, 8);
        repository.reserve(challenge);
        Receipt ready = repository.decide(challenge.id(), challenge.challengeDigest(), Outcome.READY,
                "host-ready", DIGEST, NOW.plusSeconds(1));
        assertThat(ready.outcome()).isEqualTo(Outcome.READY);
        assertThat(ready.receiptDigest()).matches("sha256:[a-f0-9]{64}");
        assertThatThrownBy(() -> repository.decide(challenge.id(), "sha256:" + "b".repeat(64),
                Outcome.READY, "host-ready", DIGEST, NOW.plusSeconds(2)))
                .isInstanceOf(IllegalStateException.class).hasMessage("runtime-readiness-decision-conflict");
        assertThatThrownBy(() -> repository.decide(challenge.id(), challenge.challengeDigest(),
                Outcome.REJECTED, "host-rejected", DIGEST, NOW.plusSeconds(2)))
                .isInstanceOf(IllegalStateException.class).hasMessage("runtime-readiness-decision-conflict");
        assertThatThrownBy(() -> repository.decide(challenge.id(), challenge.challengeDigest(),
                Outcome.READY, "different-ready-reason", DIGEST, NOW.plusSeconds(2)))
                .isInstanceOf(IllegalStateException.class).hasMessage("runtime-readiness-decision-conflict");
        assertThatThrownBy(() -> repository.decide(challenge.id(), challenge.challengeDigest(),
                Outcome.READY, "host-ready", "sha256:" + "c".repeat(64), NOW.plusSeconds(2)))
                .isInstanceOf(IllegalStateException.class).hasMessage("runtime-readiness-decision-conflict");
        assertThat(repository.decide(challenge.id(), challenge.challengeDigest(), Outcome.READY,
                "host-ready", DIGEST, NOW.plusSeconds(2))).isEqualTo(ready);
    }

    @Test void unknownDecisionIsImmutableAndOnlyExactReplayIsIdempotent() {
        Challenge challenge = challenge(UUID.randomUUID(), Phase.LIVE_ACTIVATION, 0);
        repository.reserve(challenge);
        Receipt unknown = repository.decideUnknown(challenge.id(), challenge.challengeDigest(),
                "verification-uncertain", DIGEST, null);

        assertThat(repository.decideUnknown(challenge.id(), challenge.challengeDigest(),
                "verification-uncertain", DIGEST, null)).isEqualTo(unknown);
        assertThatThrownBy(() -> repository.decideUnknown(challenge.id(), challenge.challengeDigest(),
                "different-uncertain-reason", DIGEST, null))
                .isInstanceOf(IllegalStateException.class).hasMessage("runtime-readiness-decision-conflict");
        assertThatThrownBy(() -> repository.decideUnknown(challenge.id(), challenge.challengeDigest(),
                "verification-uncertain", "sha256:" + "c".repeat(64), null))
                .isInstanceOf(IllegalStateException.class).hasMessage("runtime-readiness-decision-conflict");
        assertThatThrownBy(() -> repository.decide(challenge.id(), challenge.challengeDigest(),
                Outcome.READY, "host-ready", DIGEST, NOW.plusSeconds(1)))
                .isInstanceOf(IllegalStateException.class).hasMessage("runtime-readiness-decision-conflict");
        assertThat(repository.find(challenge.id())).contains(unknown);
    }

    @Test void rejectsStoredRowWithTamperedChallengeDigest() {
        Challenge challenge = challenge(UUID.randomUUID(), Phase.LIVE_ACTIVATION, 0);
        repository.reserve(challenge);
        jdbc.update("UPDATE runtime_readiness_receipt SET challenge_digest=? WHERE challenge_id=?",
                "sha256:" + "b".repeat(64), challenge.id());

        assertThatThrownBy(() -> repository.find(challenge.id()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("invalid-runtime-readiness-challenge-digest");
    }

    @Test void rejectsStoredRowWithTamperedReceiptDigest() {
        Challenge challenge = challenge(UUID.randomUUID(), Phase.LIVE_ACTIVATION, 0);
        repository.reserve(challenge);
        jdbc.update("UPDATE runtime_readiness_receipt SET receipt_digest=? WHERE challenge_id=?",
                "sha256:" + "b".repeat(64), challenge.id());

        assertThatThrownBy(() -> repository.find(challenge.id()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("invalid-runtime-readiness-receipt-digest");
    }

    private Challenge challenge(UUID id, Phase phase, long fence) {
        UUID incarnation = UUID.fromString("22222222-2222-2222-2222-222222222222");
        String challengeDigest = RuntimeReadinessDigests.challenge(id, runtimeId, jobId, phase,
                "runtime-instance-1", DIGEST, DIGEST, DIGEST, incarnation, DIGEST, fence, NOW);
        return new Challenge(id, runtimeId, jobId, phase, "runtime-instance-1", DIGEST, DIGEST, DIGEST,
                incarnation, DIGEST, fence, challengeDigest, NOW);
    }
}
