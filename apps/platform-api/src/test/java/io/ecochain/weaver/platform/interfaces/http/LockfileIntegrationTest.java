package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.ecochain.weaver.platform.application.lockfile.LockfileFixtures;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 真实 PostgreSQL：B1/B2、失败不落版本、漂移、事件不进 outbox
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
@Testcontainers(disabledWithoutDocker = true)
class LockfileIntegrationTest {
    private static final String USER = "lockfile-user-fixture";
    private static final String RUNTIME = "lockfile-runtime-fixture";
    private static final String RUNTIME_ID = "00000000-0000-0000-0000-0000000000aa";

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("weaver.platform.local.user-token", () -> USER);
        registry.add("weaver.platform.local.runtime-token", () -> RUNTIME);
        registry.add("weaver.platform.local.platform-token", () -> "lockfile-platform-fixture");
        registry.add("weaver.platform.dispatcher.enabled", () -> "false");
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;

    @Test
    void firstRegisterThenFailKeepsNullLockVersion() throws Exception {
        String unique = UUID.randomUUID().toString().substring(0, 8);
        String platformId = "root-" + unique;
        JsonNode first = read(userContribute(platformId, "v1",
                LockfileFixtures.singlePackage("alpha-" + unique, "1.0.0", "sha512-a"), 201));
        String s1 = first.path("stateDigest").asText();
        assertThat(first.path("stateChanged").asBoolean()).isTrue();
        JsonNode latestPending = read(runtimeGet("/internal/v1/lockfiles/latest"));
        assertThat(latestPending.path("stateDigest").asText()).isEqualTo(s1);
        assertThat(latestPending.path("status").asText()).isEqualTo("pending");
        assertThat(latestPending.get("lockVersion").isNull()).isTrue();
        read(userContribute(platformId, "v1",
                LockfileFixtures.singlePackage("alpha-" + unique, "1.0.0", "sha512-a"), 200));
        JsonNode failed = read(runtimePost("/internal/v1/lockfiles/builds", failBody(s1), 200));
        assertThat(failed.get("lockVersion").isNull()).isTrue();
        JsonNode latestFailed = read(runtimeGet("/internal/v1/lockfiles/latest"));
        assertThat(latestFailed.path("status").asText()).isEqualTo("failed");
        assertThat(latestFailed.path("lastFailureCode").asText()).isEqualTo("BUILD_FAILED");
        JsonNode events = read(runtimeGet("/internal/v1/lockfiles/events?after=0"));
        assertThat(events.path("items").isArray()).isTrue();
        assertThat(events.path("items").size()).isGreaterThan(0);
    }

    @Test
    void driftReadyReplayAndFailedAfterReadyKeepLastReady() throws Exception {
        String unique = UUID.randomUUID().toString().substring(0, 8);
        JsonNode first = read(userContribute("root-" + unique, "v1",
                LockfileFixtures.singlePackage("beta-" + unique, "1.0.0", "sha512-a"), 201));
        String s1 = first.path("stateDigest").asText();
        JsonNode second = read(userContribute("agent-" + unique, "v1",
                LockfileFixtures.singlePackage("gamma-" + unique, "2.0.0", "sha512-b"), 201));
        String s2 = second.path("stateDigest").asText();
        JsonNode beforeDrift = read(runtimeGet("/internal/v1/lockfiles/latest"));
        JsonNode drift = read(runtimePost("/internal/v1/lockfiles/builds", readyBody(s1, 'a'), 200));
        long v1 = drift.path("lockVersion").asLong();
        JsonNode latestDrift = read(runtimeGet("/internal/v1/lockfiles/latest"));
        assertThat(latestDrift.path("stateDigest").asText()).isEqualTo(s2);
        assertThat(latestDrift.get("lockVersion").isNull()).isTrue();
        assertThat(latestDrift.path("lastReadyLockVersion")).isEqualTo(beforeDrift.path("lastReadyLockVersion"));
        JsonNode s2Ready = read(runtimePost("/internal/v1/lockfiles/builds", readyBody(s2, 'b'), 200));
        long v2 = s2Ready.path("lockVersion").asLong();
        JsonNode replay = read(runtimePost("/internal/v1/lockfiles/builds", readyBody(s2, 'b'), 200));
        assertThat(replay.path("lockVersion").asLong()).isEqualTo(v2);
        JsonNode third = read(userContribute("delta-" + unique, "v1",
                LockfileFixtures.singlePackage("delta-" + unique, "3.0.0", "sha512-c"), 201));
        String s3 = third.path("stateDigest").asText();
        read(runtimePost("/internal/v1/lockfiles/builds", failBody(s3), 200));
        JsonNode latestFailed = read(runtimeGet("/internal/v1/lockfiles/latest"));
        assertThat(latestFailed.get("lockVersion").isNull()).isTrue();
        assertThat(latestFailed.path("lastReadyLockVersion").asLong()).isEqualTo(v2);
        JsonNode historic = read(runtimeGet("/internal/v1/lockfiles/" + v1));
        assertThat(historic.path("stateDigest").asText()).isEqualTo(s1);
        assertThat(runtimePost("/internal/v1/lockfiles/rollback", "{}", 404).getResponse().getStatus()).isEqualTo(404);
    }

    @Test
    void lateSuccessIsQueryableButCannotSupersedeANewerReadyTarget() throws Exception {
        String unique = UUID.randomUUID().toString().substring(0, 8);
        String old = read(userContribute("old-" + unique, "v1",
                LockfileFixtures.singlePackage("old-" + unique, "1.0.0", "sha512-a"), 201)).path("stateDigest").asText();
        String current = read(userContribute("current-" + unique, "v1",
                LockfileFixtures.singlePackage("current-" + unique, "1.0.0", "sha512-b"), 201)).path("stateDigest").asText();
        String builds = "/internal/v1/lockfiles/builds";
        String latest = "/internal/v1/lockfiles/latest";
        long ready = read(runtimePost(builds, readyBody(current, 'b'), 200)).path("lockVersion").asLong();
        JsonNode before = read(runtimeGet(latest));
        long events = count("lock_event");
        long historical = read(runtimePost(builds, readyBody(old, 'a'), 200)).path("lockVersion").asLong();
        assertThat(historical).isGreaterThan(ready);
        assertThat(read(runtimeGet("/internal/v1/lockfiles/" + historical)).path("stateDigest").asText()).isEqualTo(old);
        read(runtimePost(builds, failBody(old), 200));
        read(runtimePost(builds, readyBody(old, 'a'), 200));
        read(runtimePost(builds, readyBody(current, 'b'), 200));
        assertThat(count("lock_event")).isEqualTo(events);
        assertThat(read(runtimeGet(latest))).isEqualTo(before);
        assertThat(before.path("status").asText()).isEqualTo("ready");
        assertThat(before.path("lastReadyLockVersion").asLong()).isEqualTo(ready);
    }

    @Test
    void manualRetryRegeneratesInputAndAuthorizesExactlyOneAttempt() throws Exception {
        String unique = UUID.randomUUID().toString().substring(0, 8);
        String digest = read(userContribute("root-" + unique, "v1",
                LockfileFixtures.singlePackage("retry-" + unique, "1.0.0", "sha512-a"), 201))
                .path("stateDigest").asText();
        String builds = "/internal/v1/lockfiles/builds";
        String retry = "/internal/v1/lockfiles/retry";
        String latest = "/internal/v1/lockfiles/latest";
        ObjectNode request = json.createObjectNode().put("stateDigest", digest).put("expectedAttempts", 3);
        runtimePost(retry, request.toString(), 409);
        for (int i = 0; i < 3; i++) {
            runtimePost(builds, failBody(digest), 200);
        }
        jdbc.update("UPDATE lock_state SET content='legacy' WHERE id=1");
        jdbc.execute("ALTER TABLE lock_snapshot DISABLE TRIGGER lock_snapshot_immutable");
        try {
            jdbc.update("UPDATE lock_snapshot SET content='legacy' WHERE state_digest=?", digest);
        } finally {
            jdbc.execute("ALTER TABLE lock_snapshot ENABLE TRIGGER lock_snapshot_immutable");
        }
        long events = count("lock_event");
        JsonNode queued = read(runtimePost(retry, request.toString(), 202));
        assertThat(queued.path("status").asText()).isEqualTo("pending");
        assertThat(queued.path("content").asText()).contains("retry-" + unique);
        runtimePost(retry, request.toString(), 409);
        runtimePost(builds, failBody(digest), 200);
        assertThat(read(runtimeGet(latest))).isEqualTo(queued);
        String failure = ((ObjectNode) json.readTree(failBody(digest))).put("expectedAttempts", 3).toString();
        runtimePost(builds, failure, 200);
        runtimePost(retry, request.toString(), 409);
        assertThat(count("lock_event")).isEqualTo(events + 1);
        runtimePost(retry, request.put("expectedAttempts", 4).toString(), 202);
        runtimePost(builds, failure, 200);
        assertThat(read(runtimeGet(latest)).path("status").asText()).isEqualTo("pending");
        // Supersede this target before the success callback, so only persisted input is available.
        userContribute("next-" + unique, "v1",
                LockfileFixtures.singlePackage("next-" + unique, "1.0.0", "sha512-b"), 201);
        long ready = read(runtimePost(builds, readyBody(digest, 'a'), 200)).path("lockVersion").asLong();
        assertThat(read(runtimeGet("/internal/v1/lockfiles/" + ready)).path("content")).isEqualTo(queued.path("content"));
    }

    @Test
    void rejectsImmutableConflictRangeAndWrongRole() throws Exception {
        long outboxBefore = count("outbox_event");
        String unique = UUID.randomUUID().toString().substring(0, 8);
        String platformId = "root-" + unique;
        read(userContribute(platformId, "v1",
                LockfileFixtures.singlePackage("eps-" + unique, "1.0.0", "sha512-a"), 201));
        assertThat(read(userContribute(platformId, "v1",
                LockfileFixtures.singlePackage("eps-" + unique, "9.9.9", "sha512-z"), 409)).path("code").asText())
                .isEqualTo("lock-version-immutable");
        assertThat(read(userContribute("conflict-" + unique, "v1",
                LockfileFixtures.singlePackage("eps-" + unique, "1.0.0", "sha512-other"), 409)).path("code").asText())
                .isEqualTo("lock-package-conflict");
        assertThat(read(userContribute("range-" + unique, "v1", LockfileFixtures.ranged("^1.2.3"), 422))
                .path("code").asText()).isEqualTo("lock-pin-required");
        assertThat(count("outbox_event")).isEqualTo(outboxBefore);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_event WHERE event_type LIKE 'lock.%'", Long.class))
                .isZero();
        assertThat(userPost("/api/v1/lockfiles/contributions", contributionJson("other-" + unique, "v1",
                LockfileFixtures.singlePackage("zeta-" + unique, "1.0.0", "sha512-g")), RUNTIME, 403)
                .getResponse().getStatus()).isEqualTo(403);
        assertThat(mvc.perform(get("/internal/v1/lockfiles/latest")
                        .header("Authorization", "Bearer " + USER))
                .andReturn().getResponse().getStatus()).isEqualTo(403);
    }

    private long count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }

    private MvcResult userContribute(String sourceId, String version, String yaml, int status) throws Exception {
        return userPost("/api/v1/lockfiles/contributions", contributionJson(sourceId, version, yaml), USER, status);
    }

    private String contributionJson(String sourceId, String version, String yaml) throws Exception {
        ObjectNode body = json.createObjectNode();
        body.put("sourceKind", sourceId.startsWith("root-") ? "platform" : "agent-version");
        body.put("sourceId", sourceId);
        body.put("version", version);
        body.put("lockfile", yaml);
        return json.writeValueAsString(body);
    }

    private String readyBody(String digest, char image) {
        return json.createObjectNode()
                .put("stateDigest", digest)
                .put("buildStatus", "ready")
                .put("imageRef", LockfileFixtures.imageRef(image))
                .toString();
    }

    private String failBody(String digest) {
        return json.createObjectNode()
                .put("stateDigest", digest)
                .put("buildStatus", "failed")
                .put("failureCode", "BUILD_FAILED")
                .toString();
    }

    private MvcResult userPost(String path, String body, String token, int status) throws Exception {
        MvcResult result = mvc.perform(post(path).header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(status);
        return result;
    }

    private MvcResult runtimeGet(String path) throws Exception {
        return mvc.perform(get(path).header("Authorization", "Bearer " + RUNTIME)
                .header("X-Weaver-Runtime-Id", RUNTIME_ID)).andReturn();
    }

    private MvcResult runtimePost(String path, String body, int status) throws Exception {
        MvcResult result = mvc.perform(post(path).header("Authorization", "Bearer " + RUNTIME)
                .header("X-Weaver-Runtime-Id", RUNTIME_ID)
                .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(status);
        return result;
    }

    private JsonNode read(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }
}
