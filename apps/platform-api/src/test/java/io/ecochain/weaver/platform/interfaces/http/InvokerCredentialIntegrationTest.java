package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.infrastructure.persistence.repository.JdbcInvokerRepository;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Issue #22：外部调用入口的凭证绑定、幂等隔离与完整调用链，含 401/403 拒绝记录。
 */
@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("local")
@Testcontainers(disabledWithoutDocker = true)
class InvokerCredentialIntegrationTest {
    private static final String USER = "invoker-user-fixture";
    private static final String RUNTIME = "invoker-runtime-fixture";

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("weaver.platform.local.user-token", () -> USER);
        registry.add("weaver.platform.local.runtime-token", () -> RUNTIME);
        registry.add("weaver.platform.local.platform-token", () -> "invoker-platform-fixture");
        registry.add("weaver.platform.dispatcher.enabled", () -> false);
        registry.add("weaver.platform.admission.worker-enabled", () -> false);
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;

    @Test
    void issueBindInvokeRejectUnboundAndKeepSecretsOffTheChain() throws Exception {
        UUID deploymentId = seedLegacyDeployment("bound");
        UUID otherId = seedLegacyDeployment("other");
        InvokerHttpSupport.Issued issued = InvokerHttpSupport.issueAndBind(mvc, json, USER, deploymentId, "billing-bot");

        JsonNode stored = json.readTree(mvc.perform(get("/api/v1/invokers/" + issued.invokerId())
                        .header("Authorization", "Bearer " + USER))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertOmitsSensitiveText(stored.toString(), issued.secret(), "Bearer");
        assertSecretHint(stored, issued.secret());
        assertThat(stored.path("deploymentIds").get(0).asText()).isEqualTo(deploymentId.toString());

        Long dispatchBefore = jdbc.queryForObject("SELECT count(*) FROM outbox_event WHERE event_type='run.dispatch'",
                Long.class);
        JsonNode missing = json.readTree(invoke(deploymentId, "missing-cred", null)
                .andExpect(status().isUnauthorized()).andReturn().getResponse().getContentAsString());
        assertDeniedCallChain(missing, USER, "missing-credential", null, issued.secret());

        JsonNode invalid = json.readTree(invoke(deploymentId, "invalid-cred", "wvk_" + "f".repeat(64))
                .andExpect(status().isUnauthorized()).andReturn().getResponse().getContentAsString());
        assertDeniedCallChain(invalid, USER, "invalid-credential", null, issued.secret());

        JsonNode unbound = json.readTree(invoke(otherId, "unbound", issued.secret())
                .andExpect(status().isForbidden()).andReturn().getResponse().getContentAsString());
        assertDeniedCallChain(unbound, USER, "not-bound", issued.invokerId(), issued.secret());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_event WHERE event_type='run.dispatch'",
                Long.class)).isEqualTo(dispatchBefore);

        // 拒绝占用独立幂等作用域：同一 Idempotency-Key 补上凭证后仍可创建并派发
        invoke(deploymentId, "missing-cred", issued.secret()).andExpect(status().isCreated());

        String runBody = invoke(deploymentId, "allowed", issued.secret(), "{\"prompt\":\"ok\"}")
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        assertOmitsSensitiveText(runBody, issued.secret());
        String runId = json.readTree(runBody).path("id").asText();
        String runtimeId = json.readTree(runBody).path("runtimeId").asText();
        assertThat(listedRun(runId, "queued", USER, issued.secret()).path("keyCallOutcome").asText())
                .isEqualTo("pending");
        JsonNode evidence = json.readTree(jdbc.queryForObject(
                "SELECT evidence::text FROM run_caller_evidence WHERE run_id=?",
                String.class, UUID.fromString(runId)));
        assertOmitsSensitiveText(evidence.toString(), issued.secret());
        assertThat(evidence.path("authorization").path("decision").asText()).isEqualTo("allow");
        assertThat(evidence.path("invokerId").asText()).isEqualTo(issued.invokerId().toString());

        mvc.perform(put("/api/v1/deployments/" + deploymentId + "/invocation-key")
                        .header("Authorization", "Bearer " + USER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"invocationKey\":\"billing-bot-key\"}"))
                .andExpect(status().isCreated());
        String byKeyBody = mvc.perform(post("/api/v1/invocations/by-key/billing-bot-key/runs")
                        .header("X-Weaver-Invoker-Credential", issued.secret())
                        .header("Idempotency-Key", "by-key-allowed")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"input\":{}}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        assertOmitsSensitiveText(byKeyBody, issued.secret());
        JsonNode byKeyMissing = json.readTree(mvc.perform(post("/api/v1/invocations/by-key/billing-bot-key/runs")
                        .header("Idempotency-Key", "by-key-missing")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"input\":{}}"))
                .andExpect(status().isUnauthorized()).andReturn().getResponse().getContentAsString());
        assertDeniedCallChain(byKeyMissing, USER, "missing-credential", null, issued.secret());

        jdbc.update("UPDATE platform_run SET status='RUNNING', session_id='pi-durable-" + runId + "' WHERE id=?",
                UUID.fromString(runId));
        String session = "pi-durable-" + runId;
        String events = """
                {"events":[
                  {"runId":"%s","sessionId":"%s","cursor":0,"type":"run.started","occurredAt":"2026-09-05T00:00:01Z",
                   "payload":{"authorizationScope":{"schemaVersion":"weaver.tool-authorization-scope.v1",
                     "mcpServers":[{"id":"fake","toolAllowlist":["allowed_tool","shadow_tool"],
                       "effectiveToolAllowlist":["allowed_tool"]}],
                     "agentTools":["allowed_tool"]}}},
                  {"runId":"%s","sessionId":"%s","cursor":1,"type":"tool.call.completed","occurredAt":"2026-09-05T00:00:02Z",
                   "payload":{"schemaVersion":"weaver.tool-authorization.v1","serverId":"fake","toolName":"allowed_tool",
                     "decision":"allow","matched":{"reason":"allowlist-hit"}}},
                  {"runId":"%s","sessionId":"%s","cursor":2,"type":"tool.authorization.denied","occurredAt":"2026-09-05T00:00:03Z",
                   "payload":{"schemaVersion":"weaver.tool-authorization.v1","serverId":"fake","toolName":"allowed_tool",
                     "decision":"deny","matched":{"reason":"not-in-allowlist"}}}]
                }
                """.formatted(runId, session, runId, session, runId, session);
        mvc.perform(post("/internal/v1/runs/" + runId + "/events")
                        .header("Authorization", "Bearer " + RUNTIME)
                        .header("X-Weaver-Runtime-Id", runtimeId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(events))
                .andExpect(status().isNoContent());

        JsonNode chain = json.readTree(mvc.perform(get("/api/v1/runs/" + runId + "/events")
                        .header("X-Weaver-Invoker-Credential", issued.secret()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertOmitsSensitiveText(chain.toString(), issued.secret(), "wvk_", "Bearer", "password");
        assertThat(chain.path("events")).hasSize(3);
        JsonNode started = chain.path("events").get(0);
        JsonNode completed = chain.path("events").get(1);
        JsonNode denied = chain.path("events").get(2);
        assertThat(started.path("sessionId").asText()).isEqualTo(session);
        assertThat(completed.path("sessionId").asText()).isEqualTo(session);
        assertThat(denied.path("sessionId").asText()).isEqualTo(session);
        assertThat(started.path("payload").path("caller").path("invokerSubject").asText()).isEqualTo("billing-bot");
        assertThat(started.path("payload").path("caller").path("invokerId").asText())
                .isEqualTo(issued.invokerId().toString());
        assertThat(started.path("payload").path("caller").path("entry").asText()).isEqualTo("by-id");
        assertThat(started.path("payload").path("caller").path("authorization").path("decision").asText())
                .isEqualTo("allow");
        JsonNode mcpScope = started.path("payload").path("authorizationScope").path("mcpServers").get(0);
        assertThat(mcpScope.path("toolAllowlist").get(1).asText()).isEqualTo("shadow_tool");
        assertThat(mcpScope.path("effectiveToolAllowlist").get(0).asText()).isEqualTo("allowed_tool");
        assertThat(completed.path("type").asText()).isEqualTo("tool.call.completed");
        assertThat(completed.path("payload").path("decision").asText()).isEqualTo("allow");
        assertThat(denied.path("type").asText()).isEqualTo("tool.authorization.denied");
        assertThat(denied.path("payload").path("matched").path("reason").asText()).isEqualTo("not-in-allowlist");
    }

    @Test
    void isolatesAllowAndDenyByVerifiedInvokerAndHidesOthersRuns() throws Exception {
        UUID deploymentId = seedLegacyDeployment("shared");
        InvokerHttpSupport.Issued first = InvokerHttpSupport.issueAndBind(mvc, json, USER, deploymentId, "caller-a");
        InvokerHttpSupport.Issued second = InvokerHttpSupport.issueAndBind(mvc, json, USER, deploymentId, "caller-b");

        String firstRun = json.readTree(invoke(deploymentId, "shared-key", first.secret())
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString())
                .path("id").asText();
        String secondRun = json.readTree(invoke(deploymentId, "shared-key", second.secret())
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString())
                .path("id").asText();
        assertThat(secondRun).isNotEqualTo(firstRun);
        invoke(deploymentId, "shared-key", first.secret()).andExpect(status().isOk());

        mvc.perform(get("/api/v1/runs/" + firstRun)
                        .header("X-Weaver-Invoker-Credential", first.secret()))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/runs/" + firstRun)
                        .header("X-Weaver-Invoker-Credential", second.secret()))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/deployments")
                        .header("X-Weaver-Invoker-Credential", first.secret()))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/runs")
                        .header("X-Weaver-Invoker-Credential", first.secret())
                        .header("Idempotency-Key", "mgmt-blocked")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"deploymentId\":\"" + deploymentId + "\",\"input\":{}}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void unreadyDeploymentStillPersistsDeniedChainWithoutDispatch() throws Exception {
        UUID deploymentId = seedLegacyDeployment("unready");
        UUID runtimeId = jdbc.queryForObject("""
                SELECT r.runtime_id FROM deployment d
                JOIN deployment_revision r ON r.id=d.active_revision_id
                WHERE d.id=?
                """, UUID.class, deploymentId);
        jdbc.update("""
                INSERT INTO runtime_catalog_generation(id, runtime_id, generation, catalog_digest, generation_state, created_at)
                VALUES (?, ?, 1, ?, 'PREPARED', now())
                """, UUID.randomUUID(), runtimeId, "sha256:" + "c".repeat(64));
        mvc.perform(post("/api/v1/runs")
                        .header("Authorization", "Bearer " + USER)
                        .header("Idempotency-Key", "mgmt-unready")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"deploymentId\":\"" + deploymentId + "\",\"input\":{}}"))
                .andExpect(status().isConflict());
        Long dispatchBefore = jdbc.queryForObject("SELECT count(*) FROM outbox_event WHERE event_type='run.dispatch'",
                Long.class);
        JsonNode missing = json.readTree(invoke(deploymentId, "unready-missing", null)
                .andExpect(status().isUnauthorized()).andReturn().getResponse().getContentAsString());
        assertDeniedCallChain(missing, USER, "missing-credential", null, "wvk_" + "a".repeat(64));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_event WHERE event_type='run.dispatch'",
                Long.class)).isEqualTo(dispatchBefore);
    }

    @Test
    void listIsNewestFirstWithBoundCountAndNoSecret() throws Exception {
        UUID olderDeployment = seedLegacyDeployment("list-older");
        UUID newerDeployment = seedLegacyDeployment("list-newer");
        InvokerHttpSupport.Issued older = InvokerHttpSupport.issueAndBind(mvc, json, USER, olderDeployment, "list-older-alias");
        InvokerHttpSupport.Issued newer = InvokerHttpSupport.issueAndBind(mvc, json, USER, newerDeployment, "list-newer-alias");
        jdbc.update("UPDATE invoker SET created_at=? WHERE id=?",
                Timestamp.from(Instant.parse("2020-01-01T00:00:00Z")), older.invokerId());
        jdbc.update("UPDATE invoker SET created_at=? WHERE id=?",
                Timestamp.from(Instant.parse("2024-01-01T00:00:00Z")), newer.invokerId());
        mvc.perform(put("/api/v1/invokers/" + newer.invokerId() + "/deployments/" + olderDeployment)
                        .header("Authorization", "Bearer " + USER))
                .andExpect(status().isCreated());

        String body = mvc.perform(get("/api/v1/invokers").header("Authorization", "Bearer " + USER))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertOmitsSensitiveText(body, older.secret(), newer.secret());
        JsonNode items = json.readTree(body).path("items");
        int newerAt = indexOf(items, newer.invokerId());
        int olderAt = indexOf(items, older.invokerId());
        assertThat(newerAt).isGreaterThanOrEqualTo(0);
        assertThat(olderAt).isGreaterThan(newerAt);
        JsonNode newerRow = items.get(newerAt);
        assertThat(newerRow.path("subject").asText()).isEqualTo("list-newer-alias");
        assertThat(newerRow.path("boundDeploymentCount").asInt()).isEqualTo(2);
        assertThat(newerRow.path("deploymentIds")).hasSize(2);
        assertSecretHint(newerRow, newer.secret());
        assertSecretHint(items.get(olderAt), older.secret());
        String detail = mvc.perform(get("/api/v1/invokers/" + newer.invokerId())
                        .header("Authorization", "Bearer " + USER))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertOmitsSensitiveText(detail, newer.secret());
        assertSecretHint(json.readTree(detail), newer.secret());
    }

    @Test
    void renameKeepsSecretAndBindingsAndUpdatesCallChainSubject() throws Exception {
        UUID deploymentId = seedLegacyDeployment("rename");
        InvokerHttpSupport.Issued issued = InvokerHttpSupport.issueAndBind(mvc, json, USER, deploymentId, "before-rename");
        String hashBefore = jdbc.queryForObject(
                "SELECT secret_hash FROM invoker_credential WHERE invoker_id=? AND revoked_at IS NULL",
                String.class, issued.invokerId());
        Integer bindingsBefore = jdbc.queryForObject(
                "SELECT count(*) FROM invoker_deployment_binding WHERE invoker_id=?",
                Integer.class, issued.invokerId());

        JsonNode renamed = json.readTree(mvc.perform(put("/api/v1/invokers/" + issued.invokerId())
                        .header("Authorization", "Bearer " + USER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subject\":\"after-rename\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertOmitsSensitiveText(renamed.toString(), issued.secret());
        assertThat(renamed.path("subject").asText()).isEqualTo("after-rename");
        assertThat(renamed.path("deploymentIds").get(0).asText()).isEqualTo(deploymentId.toString());
        assertSecretHint(renamed, issued.secret());
        assertThat(jdbc.queryForObject(
                "SELECT secret_hash FROM invoker_credential WHERE invoker_id=? AND revoked_at IS NULL",
                String.class, issued.invokerId())).isEqualTo(hashBefore);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM invoker_deployment_binding WHERE invoker_id=?",
                Integer.class, issued.invokerId())).isEqualTo(bindingsBefore);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM invoker_credential WHERE invoker_id=? AND revoked_at IS NULL",
                Integer.class, issued.invokerId())).isEqualTo(1);

        String runBody = invoke(deploymentId, "rename-still-valid", issued.secret())
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String runId = json.readTree(runBody).path("id").asText();
        JsonNode evidence = json.readTree(jdbc.queryForObject(
                "SELECT evidence::text FROM run_caller_evidence WHERE run_id=?",
                String.class, UUID.fromString(runId)));
        assertOmitsSensitiveText(evidence.toString(), issued.secret());
        assertThat(evidence.path("invokerSubject").asText()).isEqualTo("after-rename");
    }

    @Test
    void rotateReplacesAllLegacyCredentialsWithoutHints() throws Exception {
        String created = mvc.perform(post("/api/v1/invokers")
                        .header("Authorization", "Bearer " + USER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subject\":\"legacy-credential\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        UUID invokerId = UUID.fromString(json.readTree(created).path("id").asText());
        jdbc.update("INSERT INTO invoker_credential(id, invoker_id, secret_hash, created_at) VALUES (?, ?, ?, ?)",
                UUID.randomUUID(), invokerId, "7".repeat(64), Timestamp.from(Instant.now()));

        jdbc.update("INSERT INTO invoker_credential(id, invoker_id, secret_hash, created_at) VALUES (?, ?, ?, ?)",
                UUID.randomUUID(), invokerId, "8".repeat(64), Timestamp.from(Instant.now()));

        String detailPath = "/api/v1/invokers/" + invokerId;
        String before = mvc.perform(get(detailPath).header("Authorization", "Bearer " + USER))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(before).has("currentSecretHint")).isFalse();

        mvc.perform(post(detailPath + "/credentials").header("Authorization", "Bearer " + USER))
                .andExpect(status().isConflict());
        String rotated = mvc.perform(post(detailPath + "/credentials/rotate")
                        .header("Authorization", "Bearer " + USER))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String secret = json.readTree(rotated).path("secret").asText();
        String after = mvc.perform(get(detailPath).header("Authorization", "Bearer " + USER))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertOmitsSensitiveText(after, secret);
        assertSecretHint(json.readTree(after), secret);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM invoker_credential WHERE invoker_id=? AND revoked_at IS NOT NULL",
                Integer.class, invokerId)).isEqualTo(2);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM invoker_credential WHERE invoker_id=? AND revoked_at IS NULL",
                Integer.class, invokerId)).isEqualTo(1);
    }

    @Test
    void repeatIssueConflictsAndRotateReplacesCredential() throws Exception {
        UUID deploymentId = seedLegacyDeployment("rotate");
        InvokerHttpSupport.Issued first = InvokerHttpSupport.issueAndBind(mvc, json, USER, deploymentId, "rotate-alias");
        mvc.perform(post("/api/v1/invokers/" + first.invokerId() + "/credentials")
                        .header("Authorization", "Bearer " + USER))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("An active credential already exists. Rotate it to issue a replacement."));
        invoke(deploymentId, "issue-conflict-keeps-first-valid", first.secret()).andExpect(status().isCreated());

        JsonNode rotated = json.readTree(mvc.perform(post("/api/v1/invokers/" + first.invokerId() + "/credentials/rotate")
                        .header("Authorization", "Bearer " + USER))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String current = rotated.path("secret").asText();
        assertThat(current.startsWith("wvk_") && !current.equals(first.secret()))
                .as("rotated credential has the expected prefix and differs from the previous credential")
                .isTrue();
        assertThat(rotated.path("subject").asText()).isEqualTo("rotate-alias");
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM invoker_credential WHERE invoker_id=? AND revoked_at IS NULL",
                Integer.class, first.invokerId())).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM invoker_credential WHERE invoker_id=? AND revoked_at IS NOT NULL",
                Integer.class, first.invokerId())).isEqualTo(1);
        String stored = mvc.perform(get("/api/v1/invokers/" + first.invokerId())
                        .header("Authorization", "Bearer " + USER))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertOmitsSensitiveText(stored, first.secret(), current);
        assertSecretHint(json.readTree(stored), current);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM audit_record WHERE resource_id=? AND action='invoker.credential-rotated'",
                Integer.class, first.invokerId().toString())).isEqualTo(1);
        String rotationAudit = jdbc.queryForObject(
                "SELECT details::text FROM audit_record WHERE resource_id=? AND action='invoker.credential-rotated'",
                String.class, first.invokerId().toString());
        assertThat(json.readTree(rotationAudit).equals(
                json.createObjectNode().put("credentialId", rotated.path("credentialId").asText())))
                .as("rotation audit contains only the credential ID").isTrue();

        JsonNode oldDenied = json.readTree(invoke(deploymentId, "rotated-old", first.secret())
                .andExpect(status().isUnauthorized()).andReturn().getResponse().getContentAsString());
        assertDeniedCallChain(oldDenied, USER, "invalid-credential", first.invokerId(), first.secret());
        String allowed = invoke(deploymentId, "rotated-new", current)
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        assertOmitsSensitiveText(allowed, current);
        assertThat(json.readTree(allowed).path("id").asText()).isNotBlank();
    }

    @Test
    void unbindDeniesNewRunAndLeavesExistingRun() throws Exception {
        UUID kept = seedLegacyDeployment("unbind-kept");
        UUID dropped = seedLegacyDeployment("unbind-dropped");
        InvokerHttpSupport.Issued issued = InvokerHttpSupport.issueAndBind(mvc, json, USER, kept, "unbind-alias");
        mvc.perform(put("/api/v1/invokers/" + issued.invokerId() + "/deployments/" + dropped)
                        .header("Authorization", "Bearer " + USER))
                .andExpect(status().isCreated());
        String beforeBody = invoke(dropped, "before-unbind", issued.secret())
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        UUID beforeId = UUID.fromString(json.readTree(beforeBody).path("id").asText());
        jdbc.update("UPDATE platform_run SET status='RUNNING' WHERE id=?", beforeId);

        JsonNode after = json.readTree(mvc.perform(delete("/api/v1/invokers/" + issued.invokerId()
                        + "/deployments/" + dropped).header("Authorization", "Bearer " + USER))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertOmitsSensitiveText(after.toString(), issued.secret());
        assertThat(after.path("deploymentIds").toString()).doesNotContain(dropped.toString());
        assertThat(after.path("deploymentIds").toString()).contains(kept.toString());
        assertThat(jdbc.queryForObject("SELECT status FROM platform_run WHERE id=?", String.class, beforeId))
                .isEqualTo("RUNNING");

        JsonNode denied = json.readTree(invoke(dropped, "after-unbind", issued.secret())
                .andExpect(status().isForbidden()).andReturn().getResponse().getContentAsString());
        assertDeniedCallChain(denied, USER, "not-bound", issued.invokerId(), issued.secret());
        invoke(kept, "still-bound", issued.secret()).andExpect(status().isCreated());
        assertThat(jdbc.queryForObject("SELECT status FROM platform_run WHERE id=?", String.class, beforeId))
                .isEqualTo("RUNNING");

        mvc.perform(put("/api/v1/invokers/" + issued.invokerId() + "/deployments/" + dropped)
                        .header("Authorization", "Bearer " + USER))
                .andExpect(status().isCreated());
        mvc.perform(put("/api/v1/invokers/" + issued.invokerId() + "/deployments/" + dropped)
                        .header("Authorization", "Bearer " + USER))
                .andExpect(status().isOk());
        invoke(dropped, "rebound", issued.secret()).andExpect(status().isCreated());
    }

    @Test
    void upgradeRevokesSupersededCredentialsAndKeepsTheirHashes() {
        String schema = "invoker_upgrade";
        var migration = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(schema);
        migration.target("34").load().migrate();
        var dataSource = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
        dataSource.setSchema(schema);
        var legacy = new JdbcTemplate(dataSource);
        UUID invokerId = UUID.randomUUID();
        Timestamp older = Timestamp.from(Instant.parse("2026-12-15T00:00:00Z"));
        Timestamp newer = Timestamp.from(Instant.parse("2026-12-16T00:00:00Z"));
        legacy.update("INSERT INTO invoker (id, subject, created_at) VALUES (?, ?, ?)",
                invokerId, "legacy-invoker", older);
        String olderHash = "a".repeat(64);
        String tiedHash = "b".repeat(64);
        String retainedHash = "c".repeat(64);
        String insert = "INSERT INTO invoker_credential (id, invoker_id, secret_hash, created_at) VALUES (?, ?, ?, ?)";
        legacy.update(insert, UUID.fromString("00000000-0000-0000-0000-000000000003"), invokerId, olderHash, older);
        legacy.update(insert, UUID.fromString("00000000-0000-0000-0000-000000000001"), invokerId, tiedHash, newer);
        legacy.update(insert, UUID.fromString("00000000-0000-0000-0000-000000000002"), invokerId, retainedHash, newer);
        migration.target("36").load().migrate();
        assertThat(legacy.queryForObject("SELECT count(*) FROM invoker_credential WHERE revoked_at IS NULL",
                Long.class)).isEqualTo(3L);

        migration.target("37").load().migrate();

        assertThat(legacy.queryForObject("SELECT count(*) FROM invoker_credential WHERE revoked_at IS NULL",
                Long.class)).isEqualTo(1L);
        assertThat(legacy.queryForList("SELECT secret_hash FROM invoker_credential", String.class))
                .containsExactlyInAnyOrder(olderHash, tiedHash, retainedHash);
        migration.target("39").load().migrate();
        var repository = new JdbcInvokerRepository(legacy);
        assertThat(repository.findBySecretHash(olderHash)).isEmpty();
        assertThat(repository.findBySecretHash(tiedHash)).isEmpty();
        assertThat(repository.findBySecretHash(retainedHash)).hasValueSatisfying(invoker -> {
            assertThat(invoker.id()).isEqualTo(invokerId);
            assertThat(invoker.disabled()).isFalse();
            assertThat(invoker.deleted()).isFalse();
        });
    }

    private static String secretHint(String secret) {
        return "wvk_****" + secret.substring(secret.length() - 4);
    }

    @Test
    void listsThisKeysRunsNewestFirstWithoutSecrets() throws Exception {
        UUID bound = seedLegacyDeployment("history-bound");
        UUID other = seedLegacyDeployment("history-other");
        InvokerHttpSupport.Issued issued = InvokerHttpSupport.issueAndBind(mvc, json, USER, bound, "history-alias");
        InvokerHttpSupport.Issued stranger = InvokerHttpSupport.issueAndBind(mvc, json, USER, other, "other-alias");

        String succeededId = json.readTree(invoke(bound, "history-ok", issued.secret())
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).path("id").asText();
        String failedId = json.readTree(invoke(bound, "history-fail", issued.secret())
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).path("id").asText();
        String runningId = json.readTree(invoke(bound, "history-running", issued.secret())
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).path("id").asText();
        jdbc.update("UPDATE platform_run SET status='SUCCEEDED', created_at=? WHERE id=?",
                Timestamp.from(Instant.parse("2026-12-16T00:00:03Z")), UUID.fromString(succeededId));
        jdbc.update("UPDATE platform_run SET status='FAILED', created_at=? WHERE id=?",
                Timestamp.from(Instant.parse("2026-12-16T00:00:02Z")), UUID.fromString(failedId));
        jdbc.update("UPDATE platform_run SET status='RUNNING', created_at=? WHERE id=?",
                Timestamp.from(Instant.parse("2026-12-16T00:00:01Z")), UUID.fromString(runningId));

        JsonNode unbound = json.readTree(invoke(other, "history-unbound", issued.secret())
                .andExpect(status().isForbidden()).andReturn().getResponse().getContentAsString());
        String deniedId = unbound.path("runId").asText();
        jdbc.update("UPDATE platform_run SET created_at=? WHERE id=?",
                Timestamp.from(Instant.parse("2026-12-16T00:00:04Z")), UUID.fromString(deniedId));

        String strangerRun = json.readTree(invoke(other, "history-stranger", stranger.secret())
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).path("id").asText();

        JsonNode rotated = json.readTree(mvc.perform(post("/api/v1/invokers/" + issued.invokerId() + "/credentials/rotate")
                        .header("Authorization", "Bearer " + USER))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String current = rotated.path("secret").asText();
        JsonNode revoked = json.readTree(invoke(bound, "history-revoked", issued.secret())
                .andExpect(status().isUnauthorized()).andReturn().getResponse().getContentAsString());
        String revokedId = revoked.path("runId").asText();
        assertDeniedCallChain(revoked, USER, "invalid-credential", issued.invokerId(), issued.secret());
        jdbc.update("UPDATE platform_run SET created_at=? WHERE id=?",
                Timestamp.from(Instant.parse("2026-12-16T00:00:05Z")), UUID.fromString(revokedId));
        jdbc.update("UPDATE platform_run SET status='RUNNING' WHERE id=?", UUID.fromString(runningId));

        mvc.perform(put("/api/v1/invokers/" + issued.invokerId())
                        .header("Authorization", "Bearer " + USER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subject\":\"updated-history-alias\"}"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/runs/" + succeededId + "/events").header("Authorization", "Bearer " + USER))
                .andExpect(status().isOk()).andExpect(jsonPath("$.events").isEmpty());
        mvc.perform(get("/api/v1/runs/" + succeededId).header("Authorization", "Bearer " + USER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.keyCaller.invokerId").value(issued.invokerId().toString()))
                .andExpect(jsonPath("$.keyCaller.invokerSubject").value("updated-history-alias"))
                .andExpect(jsonPath("$.keyCallOutcome").value("succeeded"));
        assertThat(listedRun(succeededId, "succeeded", USER, current).path("keyCallOutcome").asText())
                .isEqualTo("succeeded");

        String body = mvc.perform(get("/api/v1/invokers/" + issued.invokerId() + "/runs")
                        .header("Authorization", "Bearer " + USER))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertOmitsSensitiveText(body, issued.secret(), current, stranger.secret(), "wvk_", "secret_hash");
        JsonNode items = json.readTree(body).path("items");
        assertThat(items).hasSize(5);
        assertThat(items.get(0).path("runId").asText()).isEqualTo(revokedId);
        assertThat(items.get(0).path("outcome").asText()).isEqualTo("denied");
        assertThat(items.get(0).path("runStatus").asText()).isEqualTo("failed");
        assertThat(items.get(1).path("runId").asText()).isEqualTo(deniedId);
        assertThat(items.get(1).path("outcome").asText()).isEqualTo("denied");
        assertThat(items.get(1).path("deploymentId").asText()).isEqualTo(other.toString());
        assertThat(items.get(2).path("runId").asText()).isEqualTo(succeededId);
        assertThat(items.get(2).path("outcome").asText()).isEqualTo("succeeded");
        assertThat(items.get(2).path("deploymentName").asText()).contains("history-bound");
        assertThat(items.get(3).path("runId").asText()).isEqualTo(failedId);
        assertThat(items.get(3).path("outcome").asText()).isEqualTo("failed");
        assertThat(items.get(4).path("runId").asText()).isEqualTo(runningId);
        assertThat(items.get(4).path("outcome").asText()).isEqualTo("pending");
        assertThat(items.get(4).path("runStatus").asText()).isEqualTo("running");
        assertThat(items.findValuesAsText("runId")).doesNotContain(strangerRun);
        assertThat(jdbc.queryForObject("SELECT status FROM platform_run WHERE id=?", String.class,
                UUID.fromString(runningId))).isEqualTo("RUNNING");
    }

    @Test
    void disableEnableAndDeleteRejectNewCallsWithoutCancellingRuns() throws Exception {
        UUID deploymentId = seedLegacyDeployment("lifecycle");
        UUID otherId = seedLegacyDeployment("lifecycle-other");
        InvokerHttpSupport.Issued issued = InvokerHttpSupport.issueAndBind(mvc, json, USER, deploymentId, "lifecycle-alias");

        String runningId = json.readTree(invoke(deploymentId, "lifecycle-inflight", issued.secret())
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).path("id").asText();
        jdbc.update("UPDATE platform_run SET status='RUNNING' WHERE id=?", UUID.fromString(runningId));
        Long cancelsBefore = jdbc.queryForObject(
                "SELECT count(*) FROM outbox_event WHERE event_type='run.cancel'", Long.class);

        JsonNode disabled = json.readTree(mvc.perform(post("/api/v1/invokers/" + issued.invokerId() + "/disable")
                        .header("Authorization", "Bearer " + USER))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(disabled.path("status").asText()).isEqualTo("disabled");
        assertSecretHint(disabled, issued.secret());
        assertOmitsSensitiveText(disabled.toString(), issued.secret());
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM invoker_credential WHERE invoker_id=? AND revoked_at IS NULL",
                Long.class, issued.invokerId())).isEqualTo(1L);
        JsonNode listed = json.readTree(mvc.perform(get("/api/v1/invokers")
                        .header("Authorization", "Bearer " + USER))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(listed.findValuesAsText("id")).contains(issued.invokerId().toString());
        assertThat(listed.findValuesAsText("status")).contains("disabled");

        JsonNode denied = json.readTree(invoke(deploymentId, "lifecycle-disabled", issued.secret())
                .andExpect(status().isUnauthorized()).andReturn().getResponse().getContentAsString());
        assertDeniedCallChain(denied, USER, "invoker-disabled", issued.invokerId(), issued.secret());
        assertStillRunning(runningId, cancelsBefore);

        String rotateBody = mvc.perform(post("/api/v1/invokers/" + issued.invokerId() + "/credentials/rotate")
                        .header("Authorization", "Bearer " + USER))
                .andExpect(status().isConflict()).andReturn().getResponse().getContentAsString();
        assertOmitsSensitiveText(rotateBody, issued.secret());
        assertThat(json.readTree(rotateBody).path("type").asText()).endsWith("/invoker-disabled");
        mvc.perform(post("/api/v1/invokers/" + issued.invokerId() + "/credentials")
                        .header("Authorization", "Bearer " + USER))
                .andExpect(status().isConflict());

        mvc.perform(put("/api/v1/invokers/" + issued.invokerId())
                        .header("Authorization", "Bearer " + USER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subject\":\"lifecycle-renamed\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("disabled"))
                .andExpect(jsonPath("$.subject").value("lifecycle-renamed"));
        mvc.perform(delete("/api/v1/invokers/" + issued.invokerId() + "/deployments/" + deploymentId)
                        .header("Authorization", "Bearer " + USER))
                .andExpect(status().isOk());
        mvc.perform(put("/api/v1/invokers/" + issued.invokerId() + "/deployments/" + deploymentId)
                        .header("Authorization", "Bearer " + USER))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("disabled"));
        String history = mvc.perform(get("/api/v1/invokers/" + issued.invokerId() + "/runs")
                        .header("Authorization", "Bearer " + USER))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertOmitsSensitiveText(history, issued.secret(), "wvk_");
        assertThat(json.readTree(history).findValuesAsText("outcome")).contains("denied");

        JsonNode enabled = json.readTree(mvc.perform(post("/api/v1/invokers/" + issued.invokerId() + "/enable")
                        .header("Authorization", "Bearer " + USER))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(enabled.path("status").asText()).isEqualTo("enabled");
        assertOmitsSensitiveText(enabled.toString(), issued.secret());
        invoke(deploymentId, "lifecycle-enabled", issued.secret()).andExpect(status().isCreated());

        String laterId = json.readTree(invoke(deploymentId, "lifecycle-later", issued.secret())
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).path("id").asText();
        jdbc.update("UPDATE platform_run SET status='RUNNING' WHERE id=?", UUID.fromString(laterId));

        mvc.perform(post("/api/v1/invokers/" + issued.invokerId() + "/disable")
                        .header("Authorization", "Bearer " + USER))
                .andExpect(status().isOk());
        mvc.perform(delete("/api/v1/invokers/" + issued.invokerId())
                        .header("Authorization", "Bearer " + USER))
                .andExpect(status().isNoContent());

        JsonNode afterDelete = json.readTree(mvc.perform(get("/api/v1/invokers")
                        .header("Authorization", "Bearer " + USER))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(afterDelete.findValuesAsText("id")).doesNotContain(issued.invokerId().toString());
        mvc.perform(get("/api/v1/invokers/" + issued.invokerId())
                        .header("Authorization", "Bearer " + USER))
                .andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM invoker_credential WHERE invoker_id=? AND revoked_at IS NULL",
                Long.class, issued.invokerId())).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM invoker_deployment_binding WHERE invoker_id=?",
                Long.class, issued.invokerId())).isZero();

        JsonNode deletedCall = json.readTree(invoke(deploymentId, "lifecycle-deleted", issued.secret())
                .andExpect(status().isUnauthorized()).andReturn().getResponse().getContentAsString());
        assertDeniedCallChain(deletedCall, USER, "invoker-deleted", issued.invokerId(), issued.secret());
        invoke(otherId, "lifecycle-deleted-other", issued.secret()).andExpect(status().isUnauthorized());
        assertStillRunning(runningId, cancelsBefore);
        assertStillRunning(laterId, cancelsBefore);
        mvc.perform(get("/api/v1/runs/" + runningId).header("Authorization", "Bearer " + USER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.keyCaller.invokerId").value(issued.invokerId().toString()))
                .andExpect(jsonPath("$.keyCaller.invokerSubject").value("lifecycle-alias"))
                .andExpect(jsonPath("$.status").value("running"));
        mvc.perform(get("/api/v1/runs/" + deletedCall.path("runId").asText()).header("Authorization", "Bearer " + USER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.keyCallOutcome").value("denied"))
                .andExpect(jsonPath("$.keyCaller.invokerId").value(issued.invokerId().toString()))
                .andExpect(jsonPath("$.keyCaller.invokerSubject").value("lifecycle-renamed"));
    }

    private void assertStillRunning(String runId, Long cancelsBefore) {
        assertThat(jdbc.queryForObject("SELECT status FROM platform_run WHERE id=?", String.class,
                UUID.fromString(runId))).isEqualTo("RUNNING");
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM outbox_event WHERE event_type='run.cancel'", Long.class)).isEqualTo(cancelsBefore);
    }

    private int indexOf(JsonNode items, UUID id) {
        for (int index = 0; index < items.size(); index += 1) {
            if (id.toString().equals(items.get(index).path("id").asText())) {
                return index;
            }
        }
        return -1;
    }

    /**
     * 外部调用被拒后必须留下同链记录：FAILED、invocation.authorization.denied、无派发、无密钥。
     *
     * @param problem      401/403 问题详情
     * @param userToken    读链用的管理 Bearer
     * @param reason       链上匹配原因
     * @param invokerId    已知调用方；缺失/无效时为 null
     * @param secret       明文凭证，不得出现在链上
     */
    private void assertDeniedCallChain(JsonNode problem, String userToken, String reason, UUID invokerId, String secret)
            throws Exception {
        String runId = problem.path("runId").asText();
        assertThat(runId).isNotBlank();
        JsonNode run = json.readTree(mvc.perform(get("/api/v1/runs/" + runId)
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertOmitsSensitiveText(run.toString(), secret);
        assertThat(run.path("status").asText()).isEqualTo("failed");
        JsonNode listed = listedRun(runId, "failed", userToken, secret);
        assertThat(listed.path("status").asText()).isEqualTo("failed");
        assertThat(listed.path("keyCallOutcome").asText()).isEqualTo("denied");
        assertThat(run.path("keyCallOutcome").asText()).isEqualTo("denied");
        if (invokerId == null) {
            assertThat(run.has("keyCaller")).isFalse();
        } else {
            assertThat(run.path("keyCaller").path("invokerId").asText()).isEqualTo(invokerId.toString());
        }
        JsonNode chain = json.readTree(mvc.perform(get("/api/v1/runs/" + runId + "/events")
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertOmitsSensitiveText(chain.toString(), secret, "wvk_", "Bearer");
        assertThat(chain.path("events")).hasSize(2);
        JsonNode started = chain.path("events").get(0);
        JsonNode denied = chain.path("events").get(1);
        assertThat(started.path("type").asText()).isEqualTo("run.started");
        assertThat(started.path("sessionId").asText()).isEqualTo("weaver-denied-" + runId);
        assertThat(denied.path("sessionId").asText()).isEqualTo(started.path("sessionId").asText());
        assertThat(denied.path("type").asText()).isEqualTo("invocation.authorization.denied");
        assertThat(denied.path("payload").path("decision").asText()).isEqualTo("deny");
        assertThat(denied.path("payload").path("matched").path("reason").asText()).isEqualTo(reason);
        assertThat(started.path("payload").path("authorizationScope").path("reason").asText()).isEqualTo(reason);
        assertThat(started.path("payload").path("caller").path("actorSubject").asText()).isNotBlank();
        assertThat(started.path("payload").path("caller").path("authorization").path("decision").asText())
                .isEqualTo("deny");
        if (invokerId != null) {
            assertThat(started.path("payload").path("caller").path("invokerId").asText())
                    .isEqualTo(invokerId.toString());
        }
    }

    private JsonNode listedRun(String runId, String status, String userToken, String secret) throws Exception {
        String body = mvc.perform(get("/api/v1/runs").param("runId", runId).param("status", status)
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertOmitsSensitiveText(body, secret);
        JsonNode items = json.readTree(body).path("items");
        assertThat(items).hasSize(1);
        assertThat(items.get(0).path("id").asText()).isEqualTo(runId);
        return items.get(0);
    }

    private static void assertSecretHint(JsonNode response, String secret) {
        assertThat(response.path("currentSecretHint").asText().equals(secretHint(secret)))
                .as("current credential hint matches the masked suffix").isTrue();
    }

    private static void assertOmitsSensitiveText(String actual, String... forbidden) {
        for (String fragment : forbidden) {
            assertThat(actual.contains(fragment)).as("response or evidence contains sensitive text").isFalse();
        }
    }

    /**
     * 只走外部最小入口：不带管理 Bearer，凭证可空。
     *
     * @param deploymentId Deployment
     * @param key          Idempotency-Key
     * @param secret       调用方密钥；可空
     * @return MockMvc 结果动作
     */
    private org.springframework.test.web.servlet.ResultActions invoke(UUID deploymentId, String key, String secret)
            throws Exception {
        return invoke(deploymentId, key, secret, "{}");
    }

    /**
     * @param deploymentId Deployment
     * @param key          Idempotency-Key
     * @param secret       调用方密钥；可空
     * @param inputJson    input 对象 JSON
     * @return MockMvc 结果动作
     */
    private org.springframework.test.web.servlet.ResultActions invoke(UUID deploymentId, String key, String secret,
            String inputJson) throws Exception {
        var request = post("/api/v1/invocations/by-id/" + deploymentId + "/runs")
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"input\":" + inputJson + "}");
        if (secret != null) {
            request.header("X-Weaver-Invoker-Credential", secret);
        }
        return mvc.perform(request);
    }

    private UUID seedLegacyDeployment(String name) throws Exception {
        JsonNode agent = json.readTree(mvc.perform(post("/api/v1/agents")
                        .header("Authorization", "Bearer " + USER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"invoker-" + name + "\",\"owner\":\"qa\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        JsonNode version = json.readTree(mvc.perform(post("/api/v1/agents/" + agent.path("id").asText() + "/versions")
                        .header("Authorization", "Bearer " + USER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"version":"1.0.0","artifactUri":"file:///offline/sample","digest":"sha256:%s","manifest":{}}
                                """.formatted("a".repeat(64))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        JsonNode runtime = json.readTree(mvc.perform(post("/api/v1/runtimes")
                        .header("Authorization", "Bearer " + USER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"invoker-runtime-%s","adapterVersion":"1","endpoint":"http://127.0.0.1:1",
                                 "capabilities":[],"studio":{"enabled":false,"sessionDeepLink":"none"}}
                                """.formatted(name)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        JsonNode deployment = json.readTree(mvc.perform(post("/api/v1/deployments")
                        .header("Authorization", "Bearer " + USER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"invoker-dep-%s","agentVersionId":"%s","runtimeId":"%s","configuration":{}}
                                """.formatted(name, version.path("id").asText(), runtime.path("id").asText())))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        return UUID.fromString(deployment.path("id").asText());
    }
}
