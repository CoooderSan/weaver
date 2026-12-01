package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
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
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
@Testcontainers(disabledWithoutDocker = true)
class PlatformReadIntegrationTest {
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url",POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username",POSTGRES::getUsername);
        registry.add("spring.datasource.password",POSTGRES::getPassword);
        registry.add("weaver.platform.local.user-token",() -> "read-user");
        registry.add("weaver.platform.local.runtime-token",() -> "read-runtime");
        registry.add("weaver.platform.local.platform-token",() -> "read-platform-fixture");
    }
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;

    @Test
    void pagesEqualTimestampsWithoutDuplicationAndCombinesEveryFilter() throws Exception {
        Fixture f = fixture();
        List<String> ids = new ArrayList<>();
        for (int i=0;i<5;i++) ids.add(run(f));
        jdbc.update("UPDATE platform_run SET created_at=?,updated_at=? WHERE runtime_id=?",
                OffsetDateTime.parse("2026-06-01T00:00:00Z"),OffsetDateTime.parse("2026-06-01T00:00:00Z"),f.runtime());
        ids.sort(java.util.Comparator.reverseOrder());
        String cursor = null;
        List<String> seen = new ArrayList<>();
        do {
            var request = get("/api/v1/runs").header("Authorization","Bearer read-user")
                    .param("agentId",f.agent().toString()).param("runtimeId",f.runtime().toString())
                    .param("deploymentId",f.deployment().toString()).param("status","queued")
                    .param("createdAfter","2026-06-01T00:00:00Z")
                    .param("createdBefore","2026-06-02T00:00:00Z").param("limit","2");
            if (cursor != null) request.param("cursor",cursor);
            JsonNode page = json.readTree(mvc.perform(request).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString());
            for (var item : page.path("items")) {
                seen.add(item.path("id").asText());
                assertThat(item.path("agentName").asText()).startsWith("read-agent-");
                assertThat(item.path("version").asText()).isEqualTo("v1");
                assertThat(item.has("input")).isFalse();
                assertThat(item.has("result")).isFalse();
            }
            assertThat(page.has("nextCursor")).isTrue();
            cursor = page.path("nextCursor").isNull() ? null : page.path("nextCursor").asText();
        } while (cursor != null);
        assertThat(seen).containsExactlyElementsOf(ids);
        JsonNode exact = read("/api/v1/runs?runId="+ids.getFirst());
        assertThat(exact.path("items").size()).isOne();
        assertThat(read("/api/v1/runs?runtimeId="+f.runtime()+"&createdBefore=2026-06-01T00:00:00Z").path("items").size()).isZero();
        jdbc.update("UPDATE platform_run SET status='SUCCEEDED' WHERE id=?",UUID.fromString(ids.getFirst()));
        assertThat(read("/api/v1/runs?runId="+ids.getFirst()).path("items").get(0).path("status").asText()).isEqualTo("succeeded");
    }

    @Test
    void recordedRunRevisionSurvivesActiveRevisionChangeAndConfigurationIsAllowlisted() throws Exception {
        Fixture f = fixture();
        String run = run(f);
        var detail = read("/api/v1/deployments/"+f.deployment());
        assertThat(detail.path("configuration").toString()).isEqualTo("{\"timeoutMs\":60000}");
        assertThat(detail.path("configurationRedacted").asBoolean()).isTrue();
        assertThat(detail.toString()).doesNotContain("private-value","nested-secret");
        UUID next = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO deployment_revision(id,deployment_id,revision,agent_version_id,runtime_id,configuration,created_at)
                VALUES (?,?,2,?,?,'{}',CURRENT_TIMESTAMP)
                """,next,f.deployment(),f.version(),f.runtime());
        jdbc.update("UPDATE deployment SET active_revision_id=? WHERE id=?",next,f.deployment());
        assertThat(read("/api/v1/deployments/"+f.deployment()).path("revision").asInt()).isEqualTo(2);
        assertThat(read("/api/v1/runs/"+run+"/lineage").path("revision").asInt()).isEqualTo(1);
        assertThat(read("/api/v1/agents/"+f.agent()).path("id").asText()).isEqualTo(f.agent().toString());
        assertThat(read("/api/v1/runtimes/"+f.runtime()).path("health").asText()).isEqualTo("unknown");
        Fixture other = fixture();
        assertThat(read("/api/v1/deployments/"+other.deployment()).path("version").asText()).isEqualTo("v1");
        assertThat(read("/api/v1/deployments/"+other.deployment()).path("agentId")).isNotEqualTo(detail.path("agentId"));
    }

    @Test
    void rejectsInvalidQueriesMissingResourcesAndCredentialConfusion() throws Exception {
        for (String path : List.of("/api/v1/runs?limit=0","/api/v1/runs?limit=101",
                "/api/v1/runs?cursor=malformed","/api/v1/runs?status=not-a-state",
                "/api/v1/runs?runId=secret","/api/v1/runs?createdAfter=oops",
                "/api/v1/runs?limit=1&limit=2","/api/v1/runs?unknown=secret",
                "/api/v1/agents/secret")) {
            mvc.perform(get(path).header("Authorization","Bearer read-user"))
                    .andExpect(status().isBadRequest()).andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                    .andExpect(jsonPath("$.status").value(400));
        }
        for (String path : List.of("/api/v1/runs","/api/v1/agents/"+UUID.randomUUID(),
                "/api/v1/runtimes/"+UUID.randomUUID(),"/api/v1/deployments/"+UUID.randomUUID(),
                "/api/v1/runs/"+UUID.randomUUID()+"/lineage")) {
            for (String token : List.of("read-runtime","read-platform-fixture")) {
                mvc.perform(get(path).header("Authorization","Bearer "+token)).andExpect(status().isForbidden());
            }
            mvc.perform(get(path)).andExpect(status().isForbidden());
            if (!path.equals("/api/v1/runs"))
                mvc.perform(get(path).header("Authorization","Bearer read-user")).andExpect(status().isNotFound());
        }
        Fixture f = fixture();
        run(f); run(f);
        String cursor = read("/api/v1/runs?runtimeId="+f.runtime()+"&limit=1").path("nextCursor").asText();
        mvc.perform(get("/api/v1/runs").param("cursor",cursor).param("status","failed")
                .header("Authorization","Bearer read-user")).andExpect(status().isBadRequest());
    }

    @Test
    void unsafeRuntimeUrlsAndRejectedValuesNeverReachBrowser() throws Exception {
        for (String endpoint : List.of("https://user:private-value@example.com",
                "https://example.com?token=private-value","javascript:private-value")) {
            String result = mvc.perform(post("/api/v1/runtimes").header("Authorization","Bearer read-user")
                    .contentType(MediaType.APPLICATION_JSON).content(runtimeBody(UUID.randomUUID().toString(),endpoint)))
                    .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();
            assertThat(result).doesNotContain("private-value");
        }
        String studioResult = mvc.perform(post("/api/v1/runtimes").header("Authorization","Bearer read-user")
                .contentType(MediaType.APPLICATION_JSON).content("""
                {"name":"unsafe-studio","adapterVersion":"1","endpoint":"http://localhost:9000","capabilities":[],
                 "studio":{"enabled":true,"baseUrl":"https://example.com?token=private-value","sessionDeepLink":"none"}}
                """)).andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();
        assertThat(studioResult).doesNotContain("private-value");
        Fixture f = fixture();
        jdbc.update("""
                UPDATE runtime_registration SET endpoint='https://user:private-value@example.com?token=private-value',
                studio_metadata='{"enabled":true,"baseUrl":"https://example.com?token=private-value","sessionDeepLink":"none"}'
                WHERE id=?
                """,f.runtime());
        assertThat(read("/api/v1/runtimes/"+f.runtime()).toString()).doesNotContain("private-value");
        assertThat(read("/api/v1/runtimes").toString()).doesNotContain("private-value");
        String run = run(f);
        jdbc.update("UPDATE platform_run SET session_id='session-safe' WHERE id=?",UUID.fromString(run));
        assertThat(read("/api/v1/runs/"+run+"/studio-link").path("available").asBoolean()).isFalse();
        String conflict = mvc.perform(post("/api/v1/agents").header("Authorization","Bearer read-user")
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"private-value\",\"owner\":\"read\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        assertThat(conflict).isNotEmpty();
        String duplicate = mvc.perform(post("/api/v1/agents").header("Authorization","Bearer read-user")
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"private-value\",\"owner\":\"read\"}"))
                .andExpect(status().isConflict()).andReturn().getResponse().getContentAsString();
        assertThat(duplicate).doesNotContain("private-value","INSERT","SQL");
    }

    @Test
    void catalogIndexesSupportOrderedGlobalAndSelectivePages() throws Exception {
        Fixture broad = fixture();
        Fixture selected = fixture();
        for (Fixture f : List.of(broad,selected)) {
            UUID revision = jdbc.queryForObject("SELECT active_revision_id FROM deployment WHERE id=?",UUID.class,f.deployment());
            int count = f.equals(broad) ? 12000 : 100;
            jdbc.update("""
                    INSERT INTO platform_run(id,deployment_revision_id,agent_version_id,runtime_id,status,input,
                      idempotency_scope,idempotency_key,request_hash,created_at,updated_at)
                    SELECT gen_random_uuid(),?,?,?,?,'{}','query-plan',gen_random_uuid()::text,repeat('a',64),
                           CURRENT_TIMESTAMP - n * interval '1 second',CURRENT_TIMESTAMP
                    FROM generate_series(1,?) n
                    """,revision,f.version(),f.runtime(),f.equals(broad) ? "QUEUED" : "FAILED",count);
        }
        jdbc.execute("ANALYZE platform_run");
        String catalog = explain("SELECT id FROM platform_run ORDER BY created_at DESC,id DESC LIMIT 26");
        assertThat(catalog).contains("ix_platform_run_catalog");
        for (String column : List.of("status","runtime_id","agent_version_id","deployment_revision_id")) {
            Object value = switch (column) {
                case "status" -> "FAILED";
                case "runtime_id" -> selected.runtime();
                case "agent_version_id" -> selected.version();
                default -> jdbc.queryForObject("SELECT active_revision_id FROM deployment WHERE id=?",UUID.class,selected.deployment());
            };
            String plan = explain("SELECT id FROM platform_run WHERE "+column+"=? ORDER BY created_at DESC,id DESC LIMIT 26",value);
            String suffix = switch (column) {
                case "runtime_id" -> "runtime";
                case "agent_version_id" -> "version";
                case "deployment_revision_id" -> "revision";
                default -> "status";
            };
            assertThat(plan).contains("ix_platform_run_catalog_"+suffix);
        }
    }

    @Test
    void optionalStudioStringsAreOmittedInsteadOfSerializedAsNull() throws Exception {
        JsonNode created = postJson("/api/v1/runtimes", runtimeBody(UUID.randomUUID().toString(), "http://localhost:9000"));
        for (JsonNode runtime : List.of(created, read("/api/v1/runtimes/" + created.path("id").asText()))) {
            assertThat(runtime.path("studio").has("baseUrl")).isFalse();
            assertThat(runtime.path("studio").has("navigationVersion")).isFalse();
            assertThat(runtime.path("studio").path("sessionDeepLink").asText()).isEqualTo("none");
        }
        for (JsonNode runtime : read("/api/v1/runtimes").path("items")) {
            JsonNode studio = runtime.path("studio");
            if (studio.has("baseUrl")) assertThat(studio.path("baseUrl").isTextual()).isTrue();
            if (studio.has("navigationVersion")) assertThat(studio.path("navigationVersion").isTextual()).isTrue();
        }
        String runId = run(fixture());
        JsonNode link = read("/api/v1/runs/" + runId + "/studio-link");
        assertThat(link.path("available").asBoolean()).isFalse();
        assertThat(link.has("url")).isFalse();
        assertThat(link.has("sessionId")).isFalse();
    }

    private String explain(String sql, Object... args) {
        return String.join("\n",jdbc.queryForList("EXPLAIN (COSTS OFF) "+sql,String.class,args));
    }

    private Fixture fixture() throws Exception {
        String suffix = UUID.randomUUID().toString();
        UUID agent = UUID.fromString(postJson("/api/v1/agents","{\"name\":\"read-agent-"+suffix+"\",\"owner\":\"read\"}").path("id").asText());
        UUID version = UUID.fromString(postJson("/api/v1/agents/"+agent+"/versions","""
                {"version":"v1","artifactUri":"oci://example.com/generic:v1",
                 "digest":"sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","manifest":{}}
                """).path("id").asText());
        UUID runtime = UUID.fromString(postJson("/api/v1/runtimes",runtimeBody(suffix,"http://localhost:9000")).path("id").asText());
        UUID deployment = UUID.fromString(postJson("/api/v1/deployments","""
                {"name":"read-deployment-%s","agentVersionId":"%s","runtimeId":"%s",
                 "configuration":{"timeoutMs":60000,"maxOutputTokens":{"key":"nested-secret"},"token":"private-value"}}
                """.formatted(suffix,version,runtime)).path("id").asText());
        return new Fixture(agent,version,runtime,deployment);
    }

    private String run(Fixture f) throws Exception {
        return json.readTree(mvc.perform(post("/api/v1/runs").header("Authorization","Bearer read-user")
                .header("Idempotency-Key",UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"deploymentId\":\""+f.deployment()+"\",\"input\":{}}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).path("id").asText();
    }
    private JsonNode postJson(String path, String body) throws Exception {
        return json.readTree(mvc.perform(post(path).header("Authorization","Bearer read-user")
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString());
    }
    private JsonNode read(String path) throws Exception {
        return json.readTree(mvc.perform(get(path).header("Authorization","Bearer read-user"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }
    private static String runtimeBody(String name, String endpoint) {
        return """
                {"name":"read-runtime-%s","adapterVersion":"1","endpoint":"%s","capabilities":[],
                 "studio":{"enabled":false,"sessionDeepLink":"none"}}
                """.formatted(name,endpoint);
    }
    private record Fixture(UUID agent, UUID version, UUID runtime, UUID deployment) {}
}
