package io.ecochain.weaver.platform.infrastructure.persistence;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.infrastructure.persistence.repository.JdbcLockfileRepository;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers(disabledWithoutDocker = true)
class LockReleaseMigrationTest {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    private static final String TARGET = "sha256:" + "a".repeat(64);
    private static final String OLD = "sha256:" + "b".repeat(64);
    private static final String IMAGE = "registry.example.com/host@sha256:" + "c".repeat(64);

    private JdbcTemplate beforeUpgrade(String schema) {
        var ds = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Flyway.configure().dataSource(ds).schemas(schema).target("39").load().migrate();
        ds.setSchema(schema);
        var jdbc = new JdbcTemplate(ds);
        jdbc.update("""
                INSERT INTO lock_version(version, state_digest, content, image_ref, created_at)
                VALUES (1, ?, 'target', ?, now()), (2, ?, 'old', ?, now())
                """, TARGET, IMAGE, OLD, "registry.example.com/host@" + OLD);
        return jdbc;
    }

    private void upgrade(JdbcTemplate jdbc, String schema) {
        Flyway.configure().dataSource(jdbc.getDataSource()).schemas(schema).target("40").load().migrate();
    }

    @Test
    void lateOldSuccessRepairsCurrentDigestAndReissuesOnlyItsImage() throws Exception {
        var jdbc = beforeUpgrade("stalled_release");
        jdbc.update("INSERT INTO lock_state VALUES (1, ?, 'target', 'pending', 2, 1, 'BUILD_FAILED', now())", TARGET);
        jdbc.update("INSERT INTO lock_event(event_type,state_digest,payload,created_at) VALUES ('lock.changed',?,'{}',now())", TARGET);
        var repository = new JdbcLockfileRepository(jdbc);
        var cursor = repository.listEventsAfter(0).getFirst().id();
        upgrade(jdbc, "stalled_release");
        upgrade(jdbc, "stalled_release");

        var state = repository.findState().orElseThrow();
        assertThat(state.stateDigest()).isEqualTo(TARGET);
        assertThat(state.status().wire()).isEqualTo("ready");
        assertThat(state.lastReadyVersion()).isEqualTo(1L);
        assertThat(state.buildAttempts()).isZero();
        assertThat(state.lastFailureCode()).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM lock_version", Long.class)).isEqualTo(2L);
        var events = repository.listEventsAfter(cursor);
        assertThat(events).hasSize(1);
        var event = events.getFirst();
        var body = new ObjectMapper().readTree(event.payloadJson());
        assertThat(event.type().wire()).isEqualTo("lock.updated");
        assertThat(event.stateDigest()).isEqualTo(TARGET);
        assertThat(body.path("stateDigest").asText()).isEqualTo(TARGET);
        assertThat(body.path("lockVersion").asLong()).isEqualTo(1L);
        assertThat(body.path("imageRef").asText()).isEqualTo(IMAGE);
        assertThat(Instant.parse(body.path("at").asText())).isEqualTo(state.updatedAt());
    }

    @Test
    void newPendingDigestIsNotReplacedByHistoricalImage() {
        var jdbc = beforeUpgrade("new_release");
        jdbc.update("INSERT INTO lock_state VALUES (1, ?, 'new', 'pending', 2, 0, null, now())",
                "sha256:" + "d".repeat(64));
        assertUnchanged(jdbc, "new_release");
    }

    @Test
    void healthyReleaseIsNotRepublished() {
        var jdbc = beforeUpgrade("healthy_release");
        jdbc.update("INSERT INTO lock_state VALUES (1, ?, 'target', 'ready', 1, 0, null, now())", TARGET);
        assertUnchanged(jdbc, "healthy_release");
    }

    private void assertUnchanged(JdbcTemplate jdbc, String schema) {
        var repository = new JdbcLockfileRepository(jdbc);
        var before = repository.findState();
        upgrade(jdbc, schema);
        assertThat(repository.findState()).isEqualTo(before);
        assertThat(repository.listEventsAfter(0)).isEmpty();
    }
}
