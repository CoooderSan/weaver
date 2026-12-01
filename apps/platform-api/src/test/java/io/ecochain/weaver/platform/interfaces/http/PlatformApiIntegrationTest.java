package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.ecochain.weaver.platform.application.publication.WeaverCanonicalJson;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
@Testcontainers(disabledWithoutDocker = true)
class PlatformApiIntegrationTest {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("weaver.platform.local.user-token", () -> "user-only");
        registry.add("weaver.platform.local.runtime-token", () -> "runtime-only");
        registry.add("weaver.platform.local.platform-token", () -> "platform-only-fixture");
    }

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;

    @Test
    void authenticatedCrudRunIdempotencyCallbacksAndCredentialIsolation() throws Exception {
        JsonNode agent = postUser("/api/v1/agents", """
                {"name":"generic-agent","description":"Agent platform fixture","owner":"platform-team"}
                """, 201);
        String agentId = agent.path("id").asText();

        JsonNode version = postUser("/api/v1/agents/" + agentId + "/versions", """
                {"version":"1.0.0","artifactUri":"oci://registry.example/generic-agent:1.0.0",
                 "digest":"sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                 "manifest":{"entrypoint":"preset:generic"}}
                """, 201);
        String versionId = version.path("id").asText();

        JsonNode runtime = postUser("/api/v1/runtimes", """
                {"name":"demo-runtime","adapterVersion":"1.0.0","endpoint":"http://runtime.example",
                 "capabilities":["pi-durable-1.3.0"],
                 "studio":{"enabled":false,"sessionDeepLink":"none"}}
                """, 201);
        String runtimeId = runtime.path("id").asText();

        JsonNode deployment = postUser("/api/v1/deployments", """
                {"name":"generic-agent-prod","agentVersionId":"%s","runtimeId":"%s","configuration":{}}
                """.formatted(versionId, runtimeId), 201);
        String deploymentId = deployment.path("id").asText();

        String createRun = """
                {"deploymentId":"%s","input":{"prompt":"hello"}}
                """.formatted(deploymentId);
        String firstBody = mvc.perform(post("/api/v1/runs")
                        .header("Authorization", "Bearer user-only")
                        .header("Idempotency-Key", "request-1")
                        .contentType(MediaType.APPLICATION_JSON).content(createRun))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String runId = json.readTree(firstBody).path("id").asText();
        String replayBody = mvc.perform(post("/api/v1/runs")
                        .header("Authorization", "Bearer user-only")
                        .header("Idempotency-Key", "request-1")
                        .contentType(MediaType.APPLICATION_JSON).content(createRun))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(replayBody).path("id").asText()).isEqualTo(runId);

        mvc.perform(post("/api/v1/runs")
                        .header("Authorization", "Bearer user-only")
                        .header("Idempotency-Key", "request-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"deploymentId":"%s","input":{"prompt":"changed"}}
                                """.formatted(deploymentId)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.type").value("https://weaver.ecochain.dev/problems/conflict"));

        mvc.perform(get("/api/v1/runs/" + runId + "/studio-link")
                        .header("Authorization", "Bearer user-only"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.directNavigation").value(false));

        mvc.perform(post("/api/v1/agents")
                        .header("Authorization", "Bearer runtime-only")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"forbidden\",\"owner\":\"runtime\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/internal/v1/runtimes/" + runtimeId + "/heartbeat")
                        .header("Authorization", "Bearer user-only")
                        .header("X-Weaver-Runtime-Id", runtimeId)
                        .contentType(MediaType.APPLICATION_JSON).content(heartbeat()))
                .andExpect(status().isForbidden());
        mvc.perform(post("/internal/v1/runtimes/" + runtimeId + "/heartbeat")
                        .header("Authorization", "Bearer runtime-only")
                        .contentType(MediaType.APPLICATION_JSON).content(heartbeat()))
                .andExpect(status().isForbidden());
        mvc.perform(post("/internal/v1/runtimes/" + runtimeId + "/heartbeat")
                        .header("Authorization", "Bearer runtime-only")
                        .header("X-Weaver-Runtime-Id", runtimeId)
                        .contentType(MediaType.APPLICATION_JSON).content(heartbeat()))
                .andExpect(status().isNoContent());

        jdbc.update("UPDATE platform_run SET status='RUNNING', session_id='session-1' WHERE id=?",
                java.util.UUID.fromString(runId));
        mvc.perform(post("/internal/v1/runs/" + runId + "/events")
                        .header("Authorization", "Bearer runtime-only")
                        .header("X-Weaver-Runtime-Id", runtimeId)
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"events":[{"runId":"%s","sessionId":"session-1","cursor":0,
                                  "type":"run.started","occurredAt":"2026-09-05T00:00:01Z","payload":{}}]}
                                """.formatted(runId)))
                .andExpect(status().isNoContent());
        mvc.perform(post("/internal/v1/runs/" + runId + "/events")
                        .header("Authorization", "Bearer runtime-only")
                        .header("X-Weaver-Runtime-Id", runtimeId)
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"events":[{"runId":"%s","sessionId":"session-1","cursor":0,
                                  "type":"conflicting","occurredAt":"2026-09-05T00:00:01Z","payload":{}}]}
                                """.formatted(runId)))
                .andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM audit_record
                WHERE action='runtime.callback-conflict' AND resource_id=?
                """, Long.class, runId)).isOne();

        String callbackKey = "durable-callback-1";
        String keyedEvent = """
                {"events":[{"runId":"%s","sessionId":"session-1","cursor":1,
                  "type":"model.completed","occurredAt":"2026-09-05T00:00:02Z",
                  "payload":{"z":1.25,"negativeZero":-0.0,"a":2}}]}
                """.formatted(runId);
        for (String body : List.of(keyedEvent, """
                {"events":[{"payload":{"a":2,"negativeZero":-0.0,"z":1.25},"occurredAt":"2026-09-05T00:00:02Z",
                  "type":"model.completed","cursor":1,"sessionId":"session-1","runId":"%s"}]}
                """.formatted(runId))) {
            mvc.perform(post("/internal/v1/runs/" + runId + "/events")
                            .header("Authorization", "Bearer runtime-only")
                            .header("X-Weaver-Runtime-Id", runtimeId)
                            .header("Idempotency-Key", callbackKey)
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isNoContent());
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM run_event WHERE run_id=?",
                Long.class, UUID.fromString(runId))).isEqualTo(2);

        mvc.perform(post("/internal/v1/runs/" + runId + "/events")
                        .header("Authorization", "Bearer runtime-only")
                        .header("X-Weaver-Runtime-Id", runtimeId)
                        .header("Idempotency-Key", callbackKey)
                        .contentType(MediaType.APPLICATION_JSON).content(keyedEvent.replace("model.completed", "model.changed")))
                .andExpect(status().isConflict());

        String precisionKey = "durable-callback-precision";
        String preciseEvent = """
                {"events":[{"runId":"%s","sessionId":"session-1","cursor":2,
                  "type":"model.precision","occurredAt":"2026-09-05T00:00:02Z",
                  "payload":{"value":0.123456789012345678901}}]}
                """.formatted(runId);
        mvc.perform(post("/internal/v1/runs/" + runId + "/events")
                        .header("Authorization", "Bearer runtime-only")
                        .header("X-Weaver-Runtime-Id", runtimeId)
                        .header("Idempotency-Key", precisionKey)
                        .contentType(MediaType.APPLICATION_JSON).content(preciseEvent))
                .andExpect(status().isNoContent());
        mvc.perform(post("/internal/v1/runs/" + runId + "/events")
                        .header("Authorization", "Bearer runtime-only")
                        .header("X-Weaver-Runtime-Id", runtimeId)
                        .header("Idempotency-Key", precisionKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(preciseEvent.replace("0.123456789012345678901",
                                "0.123456789012345678902")))
                .andExpect(status().isConflict());

        String rollbackKey = "rollback-after-mutation-conflict";
        mvc.perform(post("/internal/v1/runs/" + runId + "/events")
                        .header("Authorization", "Bearer runtime-only")
                        .header("X-Weaver-Runtime-Id", runtimeId)
                        .header("Idempotency-Key", rollbackKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(keyedEvent.replace("\"cursor\":1", "\"cursor\":0")
                                .replace("model.completed", "model.rollback-conflict")))
                .andExpect(status().isConflict());
        mvc.perform(post("/internal/v1/runs/" + runId + "/events")
                        .header("Authorization", "Bearer runtime-only")
                        .header("X-Weaver-Runtime-Id", runtimeId)
                        .header("Idempotency-Key", rollbackKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(keyedEvent.replace("\"cursor\":1", "\"cursor\":3")
                                .replace("model.completed", "model.after-rollback")))
                .andExpect(status().isNoContent());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM run_event WHERE run_id=?",
                Long.class, UUID.fromString(runId))).isEqualTo(4);

        String result = """
                {"runId":"%s","sessionId":"session-1","outcome":"succeeded",
                 "completedAt":"2026-09-05T00:00:03Z","summary":"done",
                 "output":{"answer":42},"artifacts":[]}
                """.formatted(runId);
        for (int attempt = 0; attempt < 2; attempt++) {
            mvc.perform(post("/internal/v1/runs/" + runId + "/result")
                            .header("Authorization", "Bearer runtime-only")
                            .header("X-Weaver-Runtime-Id", runtimeId)
                            // The same key is valid in the independent result operation scope.
                            .header("Idempotency-Key", callbackKey)
                            .contentType(MediaType.APPLICATION_JSON).content(result))
                    .andExpect(status().isNoContent());
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM run_result WHERE run_id=?",
                Long.class, UUID.fromString(runId))).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM runtime_callback_command WHERE run_id=?",
                Long.class, UUID.fromString(runId))).isEqualTo(4);

        mvc.perform(post("/internal/v1/runs/" + runId + "/result")
                        .header("Authorization", "Bearer runtime-only")
                        .header("X-Weaver-Runtime-Id", runtimeId)
                        .header("Idempotency-Key", callbackKey)
                        .contentType(MediaType.APPLICATION_JSON).content(result.replace("done", "changed")))
                .andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM audit_record
                WHERE action='runtime.callback-conflict' AND resource_id=?
                """, Long.class, runId)).isEqualTo(5);

        for (String invalid : List.of("", " ", "a".repeat(256))) {
            mvc.perform(post("/internal/v1/runs/" + runId + "/events")
                            .header("Authorization", "Bearer runtime-only")
                            .header("X-Weaver-Runtime-Id", runtimeId)
                            .header("Idempotency-Key", invalid)
                            .contentType(MediaType.APPLICATION_JSON).content(keyedEvent))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(post("/internal/v1/runs/" + runId + "/events")
                        .header("Authorization", "Bearer runtime-only")
                        .header("X-Weaver-Runtime-Id", runtimeId)
                        .header("Idempotency-Key", "one", "two")
                        .contentType(MediaType.APPLICATION_JSON).content(keyedEvent))
                .andExpect(status().isBadRequest());

        mvc.perform(post("/internal/v1/runs/" + runId + "/events")
                        .header("Authorization", "Bearer runtime-only")
                        .header("X-Weaver-Runtime-Id", runtimeId)
                        .header("Idempotency-Key", "strict-shape")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(keyedEvent.replace("\"events\":[", "\"unexpected\":true,\"events\":[")))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/internal/v1/runs/" + runId + "/result")
                        .header("Authorization", "Bearer runtime-only")
                        .header("X-Weaver-Runtime-Id", runtimeId)
                        .contentType(MediaType.parseMediaType("application/json;foo=bar"))
                        .content(result))
                .andExpect(status().isBadRequest());
        for (String explicitNull : List.of(
                result.replace("\"summary\":\"done\"", "\"summary\":null"),
                result.replace("\"artifacts\":[]", "\"artifacts\":[{\"name\":\"out\",\"uri\":\"https://example.test/out\",\"mediaType\":null}]"),
                result.replace("\"artifacts\":[]", "\"artifacts\":[{\"name\":\"out\",\"uri\":\"https://example.test/out\",\"digest\":null}]"))) {
            mvc.perform(post("/internal/v1/runs/" + runId + "/result")
                            .header("Authorization", "Bearer runtime-only")
                            .header("X-Weaver-Runtime-Id", runtimeId)
                            .contentType(MediaType.APPLICATION_JSON).content(explicitNull))
                    .andExpect(status().isBadRequest());
        }
    }

    /**
     * 已鉴权 JSON GET 仍是默认轮询；未带 Bearer 的 SSE 被安全链拒绝
     */
    @Test
    void jsonRunEventsStayTheDefaultAndSseWithoutBearerIsForbidden() throws Exception {
        JsonNode agent = postUser("/api/v1/agents", """
                {"name":"sse-agent","description":"SSE fixture","owner":"platform-team"}
                """, 201);
        JsonNode version = postUser("/api/v1/agents/" + agent.path("id").asText() + "/versions", """
                {"version":"1.0.0","artifactUri":"oci://registry.example/sse-agent:1.0.0",
                 "digest":"sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                 "manifest":{"entrypoint":"preset:generic"}}
                """, 201);
        JsonNode runtime = postUser("/api/v1/runtimes", """
                {"name":"sse-runtime","adapterVersion":"1.0.0","endpoint":"http://runtime.example",
                 "capabilities":["pi-durable-1.3.0"],
                 "studio":{"enabled":false,"sessionDeepLink":"none"}}
                """, 201);
        JsonNode deployment = postUser("/api/v1/deployments", """
                {"name":"sse-agent-prod","agentVersionId":"%s","runtimeId":"%s","configuration":{}}
                """.formatted(version.path("id").asText(), runtime.path("id").asText()), 201);
        String createRun = """
                {"deploymentId":"%s","input":{"prompt":"hello"}}
                """.formatted(deployment.path("id").asText());
        String runId = json.readTree(mvc.perform(post("/api/v1/runs")
                        .header("Authorization", "Bearer user-only")
                        .header("Idempotency-Key", "sse-events-1")
                        .contentType(MediaType.APPLICATION_JSON).content(createRun))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString())
                .path("id").asText();

        mvc.perform(get("/api/v1/runs/" + runId + "/events")
                        .header("Authorization", "Bearer user-only"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.events").isArray());
        mvc.perform(get("/api/v1/runs/" + runId + "/events")
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isForbidden());
    }

    @Test
    void collectionReadsReturnCreatedResourcesAndRejectCredentialConfusion() throws Exception {
        JsonNode agent = postUser("/api/v1/agents", """
                {"name":"catalog-agent","description":"Collection fixture","owner":"catalog-team"}
                """, 201);
        String agentId = agent.path("id").asText();
        JsonNode version = postUser("/api/v1/agents/" + agentId + "/versions", """
                {"version":"2.0.0","artifactUri":"oci://registry.example/catalog-agent:2.0.0",
                 "digest":"sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                 "manifest":{"entrypoint":"preset:catalog"}}
                """, 201);
        JsonNode runtime = postUser("/api/v1/runtimes", """
                {"name":"catalog-runtime","adapterVersion":"1.0.0","endpoint":"http://catalog-runtime.example",
                 "capabilities":["pi-durable-1.3.0"],"studio":{"enabled":false,"sessionDeepLink":"none"}}
                """, 201);
        JsonNode deployment = postUser("/api/v1/deployments", """
                {"name":"catalog-deployment","agentVersionId":"%s","runtimeId":"%s","configuration":{}}
                """.formatted(version.path("id").asText(), runtime.path("id").asText()), 201);

        mvc.perform(get("/api/v1/agents").header("Authorization", "Bearer user-only"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.id == '%s')]".formatted(agentId)).exists());
        mvc.perform(get("/api/v1/agents/" + agentId + "/versions")
                        .header("Authorization", "Bearer user-only"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(version.path("id").asText()));
        mvc.perform(get("/api/v1/runtimes").header("Authorization", "Bearer user-only"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.id == '%s')]".formatted(runtime.path("id").asText())).exists());
        mvc.perform(get("/api/v1/deployments").header("Authorization", "Bearer user-only"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.id == '%s')]".formatted(deployment.path("id").asText())).exists());

        mvc.perform(get("/api/v1/agents").header("Authorization", "Bearer runtime-only"))
                .andExpect(status().isForbidden());
    }

    private JsonNode postUser(String path, String body, int expectedStatus) throws Exception {
        String response = mvc.perform(post(path)
                        .header("Authorization", "Bearer user-only")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().is(expectedStatus)).andReturn().getResponse().getContentAsString();
        return json.readTree(response);
    }

    private org.springframework.test.web.servlet.ResultActions postRuntimeHeartbeat(UUID runtimeId, String body)
            throws Exception {
        return mvc.perform(post("/internal/v1/runtimes/" + runtimeId + "/heartbeat")
                .header("Authorization", "Bearer runtime-only")
                .header("X-Weaver-Runtime-Id", runtimeId)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static String heartbeat(Instant observedAt, String adapterVersion, String capability,
                                    String runtimeInstanceId, UUID incarnationId, String configDigest) {
        return """
                {"observedAt":"%s","health":"healthy","adapterVersion":"%s","capabilities":["%s"],
                 "runtimeInstanceId":"%s","incarnationId":"%s","configDigest":"%s"}
                """.formatted(observedAt, adapterVersion, capability,
                runtimeInstanceId, incarnationId, configDigest);
    }

    private static String heartbeat() {
        return """
                {"observedAt":"2026-09-05T00:00:00Z","health":"healthy",
                 "adapterVersion":"1.0.0","capabilities":["pi-durable-1.3.0"],
                 "runtimeInstanceId":"platform-api-test","incarnationId":"69d80c8f-1299-46af-a3d4-b3c44f04e625",
                 "configDigest":"sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}
                """;
    }

    private static String digest(char value) {
        return "sha256:" + String.valueOf(value).repeat(64);
    }
}
