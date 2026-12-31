package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.ecochain.weaver.platform.application.publication.*;
import io.ecochain.weaver.platform.domain.repository.AgentVersionRepository;
import io.ecochain.weaver.platform.domain.repository.AuditRepository;
import io.ecochain.weaver.platform.infrastructure.persistence.mapper.PublicationCommandMapper;
import io.ecochain.weaver.platform.infrastructure.persistence.repository.MyBatisPublicationRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** Real isolated PostgreSQL/Flyway/MyBatis/Spring security; Host transport is a deterministic mock. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
@Testcontainers
class PublicationIntegrationTest {
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            ;

    @DynamicPropertySource static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("weaver.platform.local.user-token", () -> "publication-user-fixture");
        registry.add("weaver.platform.local.runtime-token", () -> "publication-runtime-fixture");
        registry.add("weaver.platform.local.platform-token", () -> "publication-platform-fixture");
        registry.add("weaver.platform.dispatcher.enabled", () -> "false");
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired PublicationRepository publications;
    @Autowired PublicationCommandMapper commands;
    @Autowired AgentVersionRepository versions;
    @Autowired AuditRepository audits;
    @Autowired PlatformTransactionManager transactions;
    @MockitoBean AgentHostGateway hosts;
    UUID agentId;
    UUID runtimeId;
    ObjectNode catalog;

    @BeforeEach void prepare() throws Exception {
        String unique = UUID.randomUUID().toString();
        agentId = UUID.fromString(read(crud("/api/v1/agents", "{\"name\":\"publication-" + unique + "\",\"owner\":\"offline\"}", 201)).path("id").asText());
        runtimeId = UUID.fromString(read(crud("/api/v1/runtimes", """
                {"name":"publication-%s","adapterVersion":"1","endpoint":"http://127.0.0.1:1",
                 "capabilities":[],"studio":{"enabled":false,"sessionDeepLink":"none"}}
                """.formatted(unique), 201)).path("id").asText());
        catalog = PublicationFixtures.catalog(runtimeId);
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return catalog.deepCopy();
        }).when(hosts).catalog(runtimeId);
    }

    @Test void codeRejectionsNeverReturnArtifactDataOrCallerCredentials() throws Exception {
        var descriptor = PublicationFixtures.withCodeArtifact(catalog);
        var request = PublicationFixtures.request(catalog, "v-code", "private-prompt");
        ((ObjectNode) request.path("source").path("definition")).set("codeArtifact", descriptor);
        descriptor.put("credential", "private-example");
        JsonNode invalid = read(publish(UUID.randomUUID().toString(), request.toString(), 400));
        assertThat(invalid.path("code").asText()).isEqualTo("publication-invalid-request");
        assertThat(invalid.toString()).doesNotContain("private-example", "private-prompt", PublicationFixtures.BUNDLE);
        descriptor.remove("credential");
        descriptor.put("nodeModuleAbi", "138");
        JsonNode incompatible = read(publish(UUID.randomUUID().toString(), request.toString(), 422));
        assertThat(incompatible.path("code").asText()).isEqualTo("publication-source-not-approved");
        assertThat(incompatible.toString()).doesNotContain("private-prompt", PublicationFixtures.BUNDLE, "nodeModuleAbi");
    }

    @Test void prebuiltAndDeclarativePersistDistinctVersionsReplayOfflineAndKeepOldBytes() throws Exception {
        String key = UUID.randomUUID().toString();
        ObjectNode request = PublicationFixtures.request(catalog, "v1", null);
        JsonNode first = read(publish(key, request.toString(), 201));
        UUID firstId = UUID.fromString(first.path("id").asText());
        String original = commands.stored(firstId).documentCanonical();
        assertThat(original).isEqualTo(catalog.path("prebuiltAgents").get(0).path("artifactDocumentCanonical").asText());
        JsonNode second = read(publish(UUID.randomUUID().toString(), PublicationFixtures.request(catalog, "v2", "new prompt 中文").toString(), 201));
        assertThat(second.path("digest")).isNotEqualTo(first.path("digest"));
        doThrow(new AgentAdmissionException(AgentAdmissionException.Kind.UNAVAILABLE, false)).when(hosts).catalog(runtimeId);
        clearInvocations(hosts);
        assertThat(read(publish(key, request.toString(), 200))).isEqualTo(first);
        request.put("version", "changed");
        assertThat(read(publish(key, request.toString(), 409)).path("code").asText()).isEqualTo("publication-idempotency-conflict");
        verifyNoInteractions(hosts);
        var fresh = new MyBatisPublicationRepository(commands, versions, audits,
                Clock.systemUTC(), UUID::randomUUID);
        String hash = PublicationRequest.parse(agentId, PublicationFixtures.request(catalog, "v1", null).toString()).requestHash();
        assertThat(fresh.replay("local-developer", key, hash).orElseThrow().id()).isEqualTo(firstId);
        assertThat(fresh.replay("different-principal", key, hash)).isEmpty();
        assertThat(commands.stored(firstId).documentCanonical()).isEqualTo(original);
        JsonNode collection = read(mvc.perform(get("/api/v1/agents/" + agentId + "/versions").header("Authorization", "Bearer publication-user-fixture")).andReturn());
        assertThat(collection.path("items").size()).isEqualTo(2);
    }

    @Test void fixedPresetRejectsDeclarationsAndPreservesPreviouslyCommittedReplay() throws Exception {
        String key = UUID.randomUUID().toString();
        String body = PublicationFixtures.request(catalog, "v1", "离线 fixture / report").toString();
        JsonNode first = read(publish(key, body, 201));
        ((ObjectNode) catalog.path("compositions").get(0)).put("publicationMode", "prebuilt-only");
        catalog.remove("catalogDigest"); catalog.put("catalogDigest", WeaverCanonicalJson.digest(catalog));
        assertThat(read(publish(UUID.randomUUID().toString(),
                PublicationFixtures.request(catalog, "v2", "离线 fixture / report").toString(), 422)).path("code").asText())
                .isEqualTo("publication-source-not-approved");
        assertThat(read(publish(key, body, 200))).isEqualTo(first);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_version WHERE agent_id=?", Long.class, agentId)).isOne();
    }

    @Test void concurrentSameKeyCreatesExactlyOneAtomicResult() throws Exception {
        String key = UUID.randomUUID().toString();
        String body = PublicationFixtures.request(catalog, "v1", "concurrent unique " + agentId).toString();
        var responses = concurrent(key, List.of(body, body, body, body));
        assertThat(responses.stream().map(r -> r.getResponse().getStatus())).containsExactlyInAnyOrder(201, 200, 200, 200);
        var ids = new java.util.HashSet<String>();
        for (MvcResult response : responses) ids.add(read(response).path("id").asText());
        assertThat(ids).hasSize(1);
        assertCounts(1, 1, 1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_record WHERE action='agent-version.created' AND resource_id=?", Long.class, ids.iterator().next())).isOne();
    }

    @Test void differentRequestsCompeteForOneCommandAndLoserHasNoOrphan() throws Exception {
        String key = UUID.randomUUID().toString();
        var responses = concurrent(key, List.of(PublicationFixtures.request(catalog, "v1", "first " + agentId).toString(),
                PublicationFixtures.request(catalog, "v2", "second " + agentId).toString()));
        assertThat(responses.stream().map(r -> r.getResponse().getStatus())).containsExactlyInAnyOrder(201, 409);
        assertCounts(1, 1, 1);
    }

    @Test void uniquenessConflictsRollbackContentCommandAndAudit() throws Exception {
        String first = PublicationFixtures.request(catalog, "v1", "same content " + agentId).toString();
        publish(UUID.randomUUID().toString(), first, 201);
        publish(UUID.randomUUID().toString(), PublicationFixtures.request(catalog, "v2", "same content " + agentId).toString(), 409);
        String newPrompt = "new content conflict " + agentId;
        String body = PublicationFixtures.request(catalog, "v1", newPrompt).toString();
        var approved = PublicationRequest.parse(agentId, body).approve(catalog);
        publish(UUID.randomUUID().toString(), body, 409);
        assertThat(commands.document(approved.artifact().path("digest").asText())).isNull();
        assertCounts(1, 1, 1);
    }

    @Test void databaseRejectsMutationIncompleteCommandsAndRollsBackFailedAudit() throws Exception {
        JsonNode first = read(publish(UUID.randomUUID().toString(), PublicationFixtures.request(catalog, "v1", "immutable " + agentId).toString(), 201));
        UUID id = UUID.fromString(first.path("id").asText());
        for (String table : List.of("agent_artifact_document", "agent_publication", "resource_command")) {
            String selector = switch (table) {
                case "agent_artifact_document" -> "digest='" + first.path("digest").asText() + "'";
                case "agent_publication" -> "agent_version_id='" + id + "'";
                default -> "result_id='" + id + "'";
            };
            assertThatThrownBy(() -> jdbc.update("UPDATE " + table + " SET created_at=created_at WHERE " + selector)).isInstanceOf(org.springframework.dao.DataAccessException.class);
            assertThatThrownBy(() -> jdbc.update("DELETE FROM " + table + " WHERE " + selector)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        }
        var tx = new TransactionTemplate(transactions);
        String missingKey = UUID.randomUUID().toString();
        assertThatThrownBy(() -> tx.execute(status -> commands.claim("local-user", missingKey, PublicationFixtures.CODE, UUID.randomUUID(), java.time.OffsetDateTime.now())))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(commands.command("local-user", missingKey)).isNull();
        AuditRepository failedAudit = mock(AuditRepository.class);
        doThrow(new IllegalStateException("synthetic audit failure")).when(failedAudit).append(any(), any(), any(), any(), any(), any(), any());
        var failing = new MyBatisPublicationRepository(commands, versions, failedAudit,
                Clock.systemUTC(), UUID::randomUUID);
        String key = UUID.randomUUID().toString();
        var request = PublicationRequest.parse(agentId, PublicationFixtures.request(catalog, "v2", "rollback " + agentId).toString());
        var approved = request.approve(catalog);
        assertThatThrownBy(() -> tx.execute(status -> failing.create("local-user", key, agentId, request, approved))).hasMessage("synthetic audit failure");
        assertThat(commands.command("local-user", key)).isNull();
        assertThat(commands.document(approved.artifact().path("digest").asText())).isNull();
        assertCounts(1, 1, 1);
    }

    @Test void legacyGuardRejectsManagedRegistrationDeploymentAndPreexistingRevisionRun() throws Exception {
        JsonNode version = read(publish(UUID.randomUUID().toString(), PublicationFixtures.request(catalog, "v1", null).toString(), 201));
        Long outboxBefore = jdbc.queryForObject("SELECT count(*) FROM outbox_event", Long.class);
        Long auditBefore = jdbc.queryForObject("SELECT count(*) FROM audit_record", Long.class);
        String raw = """
                {"version":"raw","artifactUri":"WEAVER-AGENT-DATA:%s","digest":"%s","manifest":{}}
                """.formatted(version.path("digest").asText(), version.path("digest").asText());
        assertThat(read(crud("/api/v1/agents/" + agentId + "/versions", raw, 409)).path("code").asText()).isEqualTo("managed-publication-required");
        raw = """
                {"version":"raw","artifactUri":"file:///unapproved","digest":"%s","manifest":{"kind":"agent-data"}}
                """.formatted(version.path("digest").asText());
        assertThat(read(crud("/api/v1/agents/" + agentId + "/versions", raw, 409)).path("code").asText()).isEqualTo("managed-publication-required");
        String deployment = """
                {"name":"managed-%s","agentVersionId":"%s","runtimeId":"%s","configuration":{}}
                """.formatted(agentId, version.path("id").asText(), runtimeId);
        assertThat(read(crud("/api/v1/deployments", deployment, 400)).path("code").asText()).isEqualTo("deployment-invalid-request");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM deployment WHERE name=?", Long.class, "managed-" + agentId)).isZero();
        UUID deploymentId = UUID.randomUUID(), revisionId = UUID.randomUUID();
        jdbc.update("INSERT INTO deployment(id,name,created_at,updated_at) VALUES(?,?,now(),now())", deploymentId, "manual-fixture-" + deploymentId);
        jdbc.update("INSERT INTO deployment_revision(id,deployment_id,revision,agent_version_id,runtime_id,configuration,created_at) VALUES(?,?,1,?,?, '{}'::jsonb,now())", revisionId, deploymentId, UUID.fromString(version.path("id").asText()), runtimeId);
        jdbc.update("UPDATE deployment SET active_revision_id=? WHERE id=?", revisionId, deploymentId);
        MvcResult run = mvc.perform(post("/api/v1/runs").header("Authorization", "Bearer publication-user-fixture")
                .header("Idempotency-Key", "run-" + deploymentId).contentType(MediaType.APPLICATION_JSON)
                .content("{\"deploymentId\":\"" + deploymentId + "\",\"input\":{}}")).andReturn();
        assertThat(run.getResponse().getStatus()).isEqualTo(409);
        assertThat(read(run).path("code").asText()).isEqualTo("managed-admission-required");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM platform_run WHERE deployment_revision_id=?", Long.class, revisionId)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_event", Long.class)).isEqualTo(outboxBefore);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_record", Long.class)).isEqualTo(auditBefore);
        assertCounts(1, 1, 1);
    }

    @Test void commandRequiresCompletePublicationAndContentMustMatchExactVersion() throws Exception {
        JsonNode first = read(publish(UUID.randomUUID().toString(),
                PublicationFixtures.request(catalog, "v1", "bound content " + agentId).toString(), 201));
        var tx = new TransactionTemplate(transactions);
        for (boolean mismatchedContent : List.of(false, true)) {
            UUID rawId = UUID.randomUUID();
            String key = UUID.randomUUID().toString();
            var now = java.time.OffsetDateTime.now();
            var raw = new io.ecochain.weaver.platform.domain.model.AgentVersion(rawId, agentId,
                    "raw-" + rawId, java.net.URI.create("file:///offline-fixture"), PublicationFixtures.CODE,
                    "{}", now.toInstant());
            assertThatThrownBy(() -> tx.execute(status -> {
                assertThat(commands.claim("local-developer", key, PublicationFixtures.CODE, rawId, now)).isOne();
                assertThat(versions.saveIfAbsent(raw)).isEqualTo(AgentVersionRepository.SaveOutcome.SAVED);
                if (mismatchedContent) {
                    // Both the Version and document exist, but their digest binding is wrong.
                    commands.insertPublication(rawId, first.path("digest").asText(), runtimeId,
                            catalog.path("catalogDigest").asText(),
                            UUID.fromString(catalog.path("hostStateLineageId").asText()), null, "prebuilt", now);
                }
                // A raw Version alone must not satisfy the deferred command result FK.
                return null;
            })).isInstanceOf(org.springframework.dao.DataAccessException.class)
                    .hasStackTraceContaining(mismatchedContent
                            ? "fk_publication_version_content" : "fk_publication_command_result");
            assertThat(commands.command("local-developer", key)).isNull();
            assertThat(versions.findById(rawId)).isEmpty();
            assertThat(commands.stored(rawId)).isNull();
            assertCounts(1, 1, 1);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_artifact_document WHERE digest=?",
                Long.class, first.path("digest").asText())).isOne();
    }

    @Test void endpointRejectsWrongIdentitiesInvalidBodiesAndUnapprovedSourcesWithoutWrites() throws Exception {
        String body = PublicationFixtures.request(catalog, "v1", "fixture").toString();
        for (String credential : List.of("publication-runtime-fixture", "publication-platform-fixture", "")) {
            MvcResult result = mvc.perform(post(path()).header("Authorization", "Bearer " + credential).header("Idempotency-Key", "denied")
                    .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();
            assertThat(result.getResponse().getStatus()).isIn(401, 403);
        }
        clearInvocations(hosts);
        publish("", body, 400);
        publish("bad\u0000key", body, 400);
        publish("oversized", " ".repeat(WeaverCanonicalJson.MAX_BYTES + 1), 400);
        publish("duplicate", body.replace("\"version\":\"v1\"", "\"version\":\"v1\",\"version\":\"v2\""), 400);
        for (var request : List.of(
                post(path()).contentType(MediaType.APPLICATION_JSON).content(new byte[]{(byte) 0xc3, 0x28}),
                post(path()).contentType("application/json;charset=iso-8859-1").content(body),
                post(path()).contentType(MediaType.APPLICATION_JSON).header("Content-Encoding", "gzip").content(body),
                post(path()).contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", "second").content(body))) {
            assertThat(mvc.perform(request.header("Authorization", "Bearer publication-user-fixture")
                    .header("Idempotency-Key", "invalid-envelope")).andReturn().getResponse().getStatus()).isEqualTo(400);
        }
        verifyNoInteractions(hosts);
        ObjectNode invalid = PublicationFixtures.request(catalog, "v1", "fixture");
        ((ObjectNode) invalid.path("source")).put("compositionId", "unknown");
        assertThat(read(publish("unapproved", invalid.toString(), 422)).path("code").asText()).isEqualTo("publication-source-not-approved");
        ((ObjectNode) invalid.path("source")).put("catalogDigest", "sha256:" + "f".repeat(64));
        assertThat(read(publish("stale", invalid.toString(), 409)).path("code").asText()).isEqualTo("publication-catalog-stale");
        assertCounts(0, 0, 0);
    }

    @Test void identicalContentAcrossAgentsAndRuntimeProvenanceIsNotConfused() throws Exception {
        JsonNode first = read(publish(UUID.randomUUID().toString(), PublicationFixtures.request(catalog, "v1", null).toString(), 201));
        UUID originalAgent = agentId;
        UUID originalRuntime = runtimeId;
        prepare(); // Distinct Agent, Runtime, Host lineage and catalog identity; identical approved content.
        JsonNode second = read(publish(UUID.randomUUID().toString(), PublicationFixtures.request(catalog, "v1", null).toString(), 201));
        assertThat(first.path("digest")).isEqualTo(second.path("digest"));
        assertThat(first.path("agentId").asText()).isEqualTo(originalAgent.toString());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_artifact_document WHERE digest=?", Long.class, first.path("digest").asText())).isOne();
        assertThat(commands.stored(UUID.fromString(first.path("id").asText())).runtimeId()).isEqualTo(originalRuntime);
        assertThat(commands.stored(UUID.fromString(second.path("id").asText())).runtimeId()).isEqualTo(runtimeId);
        assertCounts(1, 1, 1);
    }

    @Test void concurrentCommittedResultWinsOverAnInFlightHostFailure() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), committed = new CountDownLatch(1);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            if (calls.getAndIncrement() == 0) {
                entered.countDown();
                if (!committed.await(10, TimeUnit.SECONDS)) throw new AssertionError("commit deadline");
                throw new AgentAdmissionException(AgentAdmissionException.Kind.UNAVAILABLE, false);
            }
            return catalog.deepCopy();
        }).when(hosts).catalog(runtimeId);
        String key = UUID.randomUUID().toString();
        String body = PublicationFixtures.request(catalog, "v1", "concurrent failure " + agentId).toString();
        try (var executor = Executors.newSingleThreadExecutor()) {
            var waiting = executor.submit(() -> perform(key, body));
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            JsonNode first;
            try { first = read(publish(key, body, 201)); }
            finally { committed.countDown(); }
            MvcResult replay = waiting.get(20, TimeUnit.SECONDS);
            assertThat(replay.getResponse().getStatus()).isEqualTo(200);
            assertThat(read(replay)).isEqualTo(first);
        }
        assertCounts(1, 1, 1);
    }

    private void assertCounts(long version, long publication, long command) {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_version WHERE agent_id=?", Long.class, agentId)).isEqualTo(version);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_publication p JOIN agent_version v ON v.id=p.agent_version_id WHERE v.agent_id=?", Long.class, agentId)).isEqualTo(publication);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM resource_command c JOIN agent_version v ON v.id=c.result_id WHERE v.agent_id=?", Long.class, agentId)).isEqualTo(command);
    }

    private List<MvcResult> concurrent(String key, List<String> bodies) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(bodies.size())) {
            var futures = bodies.stream().map(body -> executor.submit(() -> {
                if (!start.await(10, TimeUnit.SECONDS)) throw new AssertionError("fixture start deadline");
                return perform(key, body);
            })).toList();
            start.countDown();
            List<MvcResult> results = new ArrayList<>();
            for (var future : futures) results.add(future.get(20, TimeUnit.SECONDS));
            return results;
        }
    }
    private String path() { return "/api/v1/agents/" + agentId + "/publications"; }
    private MvcResult perform(String key, String body) throws Exception {
        return mvc.perform(post(path()).header("Authorization", "Bearer publication-user-fixture").header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();
    }
    private MvcResult publish(String key, String body, int status) throws Exception {
        MvcResult result = perform(key, body);
        assertThat(result.getResponse().getStatus()).as("publication status").isEqualTo(status);
        return result;
    }
    private MvcResult crud(String path, String body, int status) throws Exception {
        MvcResult result = mvc.perform(post(path).header("Authorization", "Bearer publication-user-fixture").contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(status); return result;
    }
    private JsonNode read(MvcResult result) throws Exception { return json.readTree(result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8)); }
}
