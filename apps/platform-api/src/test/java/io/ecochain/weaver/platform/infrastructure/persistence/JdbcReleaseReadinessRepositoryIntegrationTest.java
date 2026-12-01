package io.ecochain.weaver.platform.infrastructure.persistence;

import io.ecochain.weaver.platform.domain.model.ReleaseReadinessIdentity;
import io.ecochain.weaver.platform.domain.repository.ReleaseReadinessRepository;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import io.ecochain.weaver.platform.support.PostgresTestSupport;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class JdbcReleaseReadinessRepositoryIntegrationTest {
    private static final String RELEASE = "sha256:" + "a".repeat(64);
    private static final String ARTIFACT = "sha256:" + "b".repeat(64);
    private static final String RECEIPT = "sha256:" + "c".repeat(64);
    private static final Instant NOW = Instant.parse("2026-10-20T00:00:00Z");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        PostgresTestSupport.register(registry);
    }

    @BeforeAll
    static void requireDatabase() {
        Assumptions.assumeTrue(PostgresTestSupport.available(),
                "needs a Docker daemon or WEAVER_TEST_PG_URL");
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired ReleaseReadinessRepository repository;

    @BeforeEach
    void clean() {
        jdbc.update("DELETE FROM runtime_release_readiness");
    }

    @Test
    void readinessIsKeyedByTheReleaseTupleNotByAHost() {
        ReleaseReadinessIdentity identity = new ReleaseReadinessIdentity(RELEASE, ARTIFACT);
        assertThat(repository.isReady(identity)).isFalse();

        repository.markReady(identity, RECEIPT, NOW);

        assertThat(repository.isReady(identity)).isTrue();
        assertThat(repository.readyAt(identity)).contains(NOW);
        assertThat(repository.isReady(new ReleaseReadinessIdentity(RELEASE, "sha256:" + "d".repeat(64))))
                .isFalse();
    }

    @Test
    void recordingAgainRefreshesTheReceiptInsteadOfFailing() {
        ReleaseReadinessIdentity identity = new ReleaseReadinessIdentity(RELEASE, ARTIFACT);
        repository.markReady(identity, RECEIPT, NOW);
        String refreshedReceipt = "sha256:" + "e".repeat(64);
        repository.markReady(identity, refreshedReceipt, NOW.plusSeconds(60));

        assertThat(repository.isReady(identity)).isTrue();
        assertThat(jdbc.queryForObject("""
                SELECT receipt_digest FROM runtime_release_readiness
                WHERE runtime_release_digest=? AND artifact_digest=?
                """, String.class, RELEASE, ARTIFACT)).isEqualTo(refreshedReceipt);
    }
}
