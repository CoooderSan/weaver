package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.ecochain.weaver.platform.application.admission.DeploymentAdmissionWorker;
import io.ecochain.weaver.platform.application.admission.ManagedRuntimeAuthority;
import io.ecochain.weaver.platform.application.invocation.DeploymentInvocationService;
import io.ecochain.weaver.platform.application.publication.*;
import io.ecochain.weaver.platform.infrastructure.persistence.mapper.DeploymentInvocationKeyMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import java.net.URI;
import java.sql.DriverManager;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** Isolated real PostgreSQL. Synthetic data-only Host gateway, never a resident user stack. */
@SpringBootTest @AutoConfigureMockMvc(print = MockMvcPrint.NONE) @ActiveProfiles("local") @Testcontainers
class DeploymentInvocationIntegrationTest {
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("weaver.platform.local.user-token", () -> "invocation-user-fixture");
        registry.add("weaver.platform.local.runtime-token", () -> "invocation-runtime-fixture");
        registry.add("weaver.platform.local.platform-token", () -> "invocation-platform-fixture");
        registry.add("weaver.platform.dispatcher.enabled", () -> false);
        registry.add("weaver.platform.admission.worker-enabled", () -> false);
    }
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired DeploymentInvocationService bindings;
    @Autowired DeploymentInvocationKeyMapper mapper;
    @Autowired PlatformTransactionManager transactions;
    @Autowired DeploymentAdmissionWorker worker;
    @Autowired io.ecochain.weaver.platform.domain.repository.RunRepository runRepository;
    @Autowired org.apache.ibatis.session.SqlSessionFactory sessions;
    @Autowired RunWaitService waits;
    @MockitoBean AgentHostGateway hosts;
    @MockitoBean ManagedRuntimeAuthority authority;
    UUID versionId, runtimeId, deploymentId;

    @BeforeEach void setup() throws Exception {
        jdbc.update("UPDATE deployment_admission_job SET available_at=NULL WHERE status IN ('PENDING','UNKNOWN')");
        UUID agent = id(call(post("/api/v1/agents").content("{\"name\":\"" + UUID.randomUUID() + "\",\"owner\":\"offline\"}"), 201));
        runtimeId = id(call(post("/api/v1/runtimes").content("""
            {"name":"%s","adapterVersion":"1","endpoint":"http://127.0.0.1:1","capabilities":[],"studio":{"enabled":false,"sessionDeepLink":"none"}}
            """.formatted(UUID.randomUUID())), 201));
        var catalog = PublicationFixtures.catalog(runtimeId);
        when(authority.authority(runtimeId)).thenReturn(new ManagedRuntimeAuthority.Binding(URI.create("http://127.0.0.1:1"),
                UUID.fromString(catalog.path("hostStateLineageId").asText()), Set.of(PublicationFixtures.CODE)));
        when(hosts.catalog(runtimeId)).thenReturn(catalog);
        versionId = id(call(post("/api/v1/agents/" + agent + "/publications").header("Idempotency-Key", UUID.randomUUID())
                .content(json.writeValueAsString(PublicationFixtures.request(catalog, "v1", null))), 201));
        when(hosts.get(eq(runtimeId), anyString())).thenThrow(new AgentAdmissionException(AgentAdmissionException.Kind.MISSING, false));
        when(hosts.put(eq(runtimeId), anyString())).thenAnswer(call -> {
            ObjectNode receipt = (ObjectNode) WeaverCanonicalJson.parse(call.getArgument(1));
            receipt.remove("artifactDocumentCanonical");
            receipt.set("hostStateLineageId", receipt.remove("expectedHostStateLineageId"));
            receipt.put("admittedAt", "2026-09-06T00:00:00.000Z");
            return new AgentHostGateway.Installation(true, receipt);
        });
        deploymentId = deploy();
    }

    @Test void bindReadReplayAndConflictAreImmutableAndSideEffectFree() throws Exception {
        assertThat(call(get(bindingPath(deploymentId)), 200).get("invocationKey").isNull()).isTrue();
        long runs = count("platform_run"), outbox = count("outbox_event"), audits = count("audit_record");
        String key = key();
        JsonNode first = bind(deploymentId, key, 201);
        assertThat(bind(deploymentId, key, 200)).isEqualTo(first);
        assertThat(call(get(bindingPath(deploymentId)), 200)).isEqualTo(first);
        bind(deploymentId, key(), 409);
        JsonNode collision = bind(deploy(), key, 409);
        assertThat(collision.toString()).doesNotContain(deploymentId.toString(), key);
        assertThat(count("platform_run")).isEqualTo(runs);
        assertThat(count("outbox_event")).isEqualTo(outbox);
        assertThat(bindingAudits(deploymentId)).isOne();
        assertThat(count("audit_record")).isEqualTo(audits + 2); // binding plus second Deployment
        assertThatThrownBy(() -> jdbc.update("UPDATE deployment_invocation_key SET invocation_key='renamed' WHERE deployment_id=?", deploymentId)).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("DELETE FROM deployment_invocation_key WHERE deployment_id=?", deploymentId)).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE deployment_invocation_key SET deployment_id=? WHERE deployment_id=?", UUID.randomUUID(), deploymentId)).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        UUID unbound = deploy();
        for (String invalid : List.of("abc\n", "abc\r", "abc\r\n", "ABC", "ab", "a".repeat(65))) {
            assertThatThrownBy(() -> jdbc.update("INSERT INTO deployment_invocation_key VALUES (?,?,now())", unbound, invalid))
                    .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        }
    }

    @Test void allThreeBindingRacesHaveExactlyOneWinnerAndAudit() throws Exception {
        String same = key();
        assertRace(deploymentId, same, deploymentId, same, 201, 200);
        assertThat(bindingAudits(deploymentId)).isOne();
        UUID a = deploy(), b = deploy(); String contested = key();
        assertRace(a, contested, b, contested, 201, 409);
        assertThat(bindingAudits(a) + bindingAudits(b)).isOne();
        UUID c = deploy();
        assertRace(c, key(), c, key(), 201, 409);
        assertThat(bindingAudits(c)).isOne();
    }

    @Test void cachedMissingReadDoesNotHideAnotherCommittedBinding() throws Exception {
        String key = key();
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            assertThat(mapper.findKey(deploymentId)).isNull();
            try (var executor = Executors.newSingleThreadExecutor()) {
                executor.submit(() -> bind(deploymentId, key, 201)).get(10, TimeUnit.SECONDS);
            } catch (Exception failure) { throw new AssertionError(failure); }
            assertThat(mapper.insert(deploymentId, key, java.time.Instant.now())).isZero();
            assertThat(mapper.findKey(deploymentId)).isEqualTo(key);
        });
    }

    @Test void auditFailureRollsBackBindingAtomically() throws Exception {
        jdbc.execute("CREATE FUNCTION reject_invocation_audit_fixture() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.action='deployment.invocation-key-bound' THEN RAISE EXCEPTION 'synthetic audit failure' USING ERRCODE='23514'; END IF; RETURN NEW; END; $$");
        jdbc.execute("CREATE TRIGGER invocation_audit_fixture BEFORE INSERT ON audit_record FOR EACH ROW EXECUTE FUNCTION reject_invocation_audit_fixture()");
        try {
            bind(deploymentId, key(), 409);
            assertThat(mapper.findKey(deploymentId)).isNull();
            assertThat(bindingAudits(deploymentId)).isZero();
        } finally {
            jdbc.execute("DROP TRIGGER invocation_audit_fixture ON audit_record");
            jdbc.execute("DROP FUNCTION reject_invocation_audit_fixture()");
        }
    }

    @Test void strictBindingGrammarBodyAndUnknownResourcesFailClosed() throws Exception {
        for (String key : List.of("ab", "A-b", "abc ", "中文", "a".repeat(65), "9ab", "abc\n")) bind(deploymentId, key, 400);
        for (String body : List.of("{}", "null", "[]", "{\"invocationKey\":null}", "{\"invocationKey\":42}",
                "{\"invocationKey\":\"abc\",\"extra\":true}", "{\"invocationKey\":\"abc\",\"invocationKey\":\"def\"}",
                "{\"invocationKey\":\"abc\"} {}")) call(put(bindingPath(deploymentId)).content(body), 400);
        call(get(bindingPath(UUID.randomUUID())), 404);
        bind(UUID.randomUUID(), key(), 404);
        call(post(runPath(key())).header("Idempotency-Key", key()).content("{\"input\":{}}"), 404);
        call(post(runPath("ABC")).header("Idempotency-Key", key()).content("{\"input\":{}}"), 400);
        assertThat(mapper.findKey(deploymentId)).isNull();
    }

    @Test void strictRunTransportRejectsAmbiguityEncodingAndOversizeBeforeSideEffects() throws Exception {
        String alias = key(); bind(deploymentId, alias, 201);
        for (String body : List.of("{}", "{\"input\":{},\"deploymentId\":\"" + deploymentId + "\"}",
                "{\"input\":{},\"input\":{}}", "{\"input\":{\"x\":1,\"x\":2}}", "{\"input\":{}} null",
                "{\"input\":" + "[".repeat(40) + "0" + "]".repeat(40) + "}", "{\"input\":" + "1".repeat(1001) + "}")) {
            call(post(runPath(alias)).header("Idempotency-Key", key()).content(body), 400);
        }
        for (String header : List.of("", " ", "a".repeat(256))) call(post(runPath(alias)).header("Idempotency-Key", header).content("{\"input\":{}}"), 400);
        call(post(runPath(alias)).content("{\"input\":{}}"), 400);
        call(post(runPath(alias)).header("Idempotency-Key", "one", "two").content("{\"input\":{}}"), 400);
        for (String type : List.of("text/plain", "application/json;charset=ISO-8859-1", "application/json;other=value")) {
            call(post(runPath(alias)).header("Idempotency-Key", key()).contentType(type).content("{\"input\":{}}"), 400);
        }
        call(post(runPath(alias)).header("Idempotency-Key", key()).header("Content-Encoding", "gzip").content("{\"input\":{}}"), 400);
        call(post(runPath(alias)).header("Idempotency-Key", key()).content(new byte[]{(byte) 0xc3, 0x28}), 400);
        call(post(runPath(alias)).header("Idempotency-Key", key()).content(" ".repeat(4 * 1024 * 1024 + 1)), 400);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM platform_run WHERE agent_version_id=?", Long.class, versionId)).isZero();
    }

    @Test void credentialsAreCheckedBeforeLookupForEveryNewRoute() throws Exception {
        long before = count("deployment_invocation_key");
        for (String token : List.of("", "invalid", "invocation-runtime-fixture", "invocation-platform-fixture")) {
            for (UUID id : List.of(deploymentId, UUID.randomUUID())) {
                for (var request : List.of(get(bindingPath(id)), put(bindingPath(id)).content("{\"invocationKey\":\"abc\"}"))) {
                    if (!token.isEmpty()) request.header("Authorization", "Bearer " + token);
                    assertThat(mvc.perform(request.contentType("application/json")).andReturn().getResponse().getStatus()).isEqualTo(403);
                }
            }
            var request = post(runPath("unknown")).content("{\"input\":{}}").header("Idempotency-Key", key());
            if (!token.isEmpty()) request.header("Authorization", "Bearer " + token);
            assertThat(mvc.perform(request.contentType("application/json")).andReturn().getResponse().getStatus()).isEqualTo(403);
        }
        assertThat(count("deployment_invocation_key")).isEqualTo(before);
    }

    @Test void uuidAndKeyReplayBothOrdersAndConcurrentlyShareOneRunAndOutbox() throws Exception {
        String alias = key(); bind(deploymentId, alias, 201); ready();
        for (boolean uuidFirst : List.of(true, false)) {
            String operation = key();
            JsonNode first = run(deploymentId, alias, uuidFirst, operation, "{\"quantity\":1.2}", 201);
            assertThat(run(deploymentId, alias, !uuidFirst, operation, "{\"quantity\":1.20}", 200)).isEqualTo(first);
            run(deploymentId, alias, !uuidFirst, operation, "{\"quantity\":2}", 409);
            assertOneDispatch(id(first));
        }
        String operation = key(); var barrier = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var a = executor.submit(() -> { barrier.await(); return rawRun(deploymentId, alias, true, operation, "{}"); });
            var b = executor.submit(() -> { barrier.await(); return rawRun(deploymentId, alias, false, operation, "{}"); });
            var first = a.get(10, TimeUnit.SECONDS); var second = b.get(10, TimeUnit.SECONDS);
            assertThat(List.of(first.getResponse().getStatus(), second.getResponse().getStatus())).containsExactlyInAnyOrder(201, 200);
            assertThat(parse(first)).isEqualTo(parse(second)); assertOneDispatch(id(parse(first)));
        }
        UUID other = deploy(); String otherAlias = key(); bind(other, otherAlias, 201);
        run(other, otherAlias, false, operation, "{}", 409);
    }

    @Test void pendingUnknownRejectedBlockNewRunsButCommittedReplayKeepsHistoricalIdentity() throws Exception {
        String alias = key(); bind(deploymentId, alias, 201);
        run(deploymentId, alias, false, key(), "{}", 409);
        ready(); String operation = key(); JsonNode first = run(deploymentId, alias, false, operation, "{}", 201);
        for (String status : List.of("UNKNOWN", "REJECTED", "PENDING")) {
            jdbc.update("UPDATE deployment_admission_job SET status=?,receipt_canonical=NULL WHERE revision_id=CAST(? AS uuid)", status, first.path("deploymentRevisionId").asText());
            run(deploymentId, alias, false, key(), "{}", 409);
            assertThat(run(deploymentId, alias, false, operation, "{}", 200)).isEqualTo(first);
            assertThat(run(deploymentId, alias, true, operation, "{}", 200)).isEqualTo(first);
        }
        assertOneDispatch(id(first));
    }

    @Test void scalarNullAndLargeExactNumericInputAreNotAgentDocumentCanonicalized() throws Exception {
        String alias = key(); bind(deploymentId, alias, 201); ready();
        for (String input : List.of("null", "true", "[]", "\"text\"", "9007199254740993", "1.234567890123456789")) {
            for (boolean uuidFirst : List.of(false, true)) {
                String operation = key();
                JsonNode first = run(deploymentId, alias, uuidFirst, operation, input, 201);
                String stored = jdbc.queryForObject("SELECT input::text FROM platform_run WHERE id=?", String.class, id(first));
                assertThat(stored).isEqualTo(input);
                assertThat(first.get("input").toString()).isEqualTo(input);
                assertThat(runRepository.findById(id(first)).orElseThrow().inputJson()).isEqualTo(input);
                assertThat(run(deploymentId, alias, uuidFirst, operation, input, 200)).isEqualTo(first);
                assertThat(run(deploymentId, alias, !uuidFirst, operation, input, 200)).isEqualTo(first);
                assertThat(call(get("/api/v1/runs/" + id(first)), 200)).isEqualTo(first);
                assertOneDispatch(id(first));
            }
        }
        call(post("/api/v1/runs").header("Idempotency-Key", key()).content("{\"deploymentId\":\"" + deploymentId + "\"}"), 400);
        // Nested exact values use the same identity under both routes, including a concurrent first write.
        String input = "{\"quantity\":1.234567890123456789,\"id\":9007199254740993}", operation = key();
        var barrier = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var a = executor.submit(() -> { barrier.await(); return rawRun(deploymentId, alias, true, operation, input); });
            var b = executor.submit(() -> { barrier.await(); return rawRun(deploymentId, alias, false, operation, input); });
            var first = a.get(10, TimeUnit.SECONDS); var second = b.get(10, TimeUnit.SECONDS);
            assertThat(List.of(first.getResponse().getStatus(), second.getResponse().getStatus())).containsExactlyInAnyOrder(201, 200);
            assertThat(parse(first)).isEqualTo(parse(second));
            assertThat(parse(first).path("input").path("quantity").asText()).isEqualTo("1.234567890123456789");
            assertOneDispatch(id(parse(first)));
        }
        run(deploymentId, alias, false, operation, "{\"quantity\":1.2345678901234567,\"id\":9007199254740993}", 409);
        assertThat(sessions.getConfiguration().getTypeHandlerRegistry()
                .getTypeHandler(JsonNode.class, org.apache.ibatis.type.JdbcType.OTHER))
                .isInstanceOf(io.ecochain.weaver.platform.infrastructure.persistence.typehandler.JsonNodeTypeHandler.class);
    }

    /** dispatcher 关闭时 Run 停在 QUEUED，等待超时必须 202 且带 runId */
    @Test void waitSecondsTimesOutWithAcceptedRunIdentity() throws Exception {
        String alias = key(); bind(deploymentId, alias, 201); ready();
        long before = count("platform_run");
        MvcResult started = raw(post(runPath(alias)).param("waitSeconds", "5")
                .header("Idempotency-Key", key()).content("{\"input\":{}}"));
        assertThat(started.getRequest().isAsyncStarted()).isTrue();
        UUID runId = jdbc.queryForObject(
                "SELECT id FROM platform_run WHERE agent_version_id=? ORDER BY created_at DESC LIMIT 1",
                UUID.class, versionId);
        waits.expire(runId);
        MvcResult finished = mvc.perform(asyncDispatch(started)).andReturn();
        assertThat(finished.getResponse().getStatus()).as(finished.getResponse().getContentAsString()).isEqualTo(202);
        JsonNode body = parse(finished);
        assertThat(body.path("id").asText()).isNotBlank();
        assertThat(body.path("status").asText()).isEqualTo("queued");
        assertThat(count("platform_run")).isEqualTo(before + 1);
    }

    /** QUEUED 取消是真实终态路径，等待方 body 必须与 GET 一致 */
    @Test void waitSecondsReturnsGetShapeAfterQueuedCancellation() throws Exception {
        String alias = key(); bind(deploymentId, alias, 201); ready();
        MvcResult started = raw(post(runPath(alias)).param("waitSeconds", "5")
                .header("Idempotency-Key", key()).content("{\"input\":{}}"));
        assertThat(started.getRequest().isAsyncStarted()).isTrue();
        UUID runId = jdbc.queryForObject(
                "SELECT id FROM platform_run WHERE agent_version_id=? ORDER BY created_at DESC LIMIT 1",
                UUID.class, versionId);
        MvcResult cancelled = raw(post("/api/v1/runs/" + runId + "/cancel")
                .content("{\"requestedAt\":\"2026-11-03T00:00:00Z\",\"reason\":\"wait-test\"}"));
        assertThat(cancelled.getResponse().getStatus()).isEqualTo(202);
        MvcResult finished = mvc.perform(asyncDispatch(started)).andReturn();
        assertThat(finished.getResponse().getStatus()).as(finished.getResponse().getContentAsString()).isEqualTo(200);
        JsonNode body = parse(finished);
        assertThat(body).isEqualTo(call(get("/api/v1/runs/" + runId), 200));
        assertThat(body.path("status").asText()).isEqualTo("cancelled");
    }

    /** 非法 waitSeconds 在 createRun 之前失败，不能留下 Run；0 仍走立即 201 */
    @Test void invalidWaitSecondsFailsClosedBeforeCreate() throws Exception {
        String alias = key(); bind(deploymentId, alias, 201); ready();
        long before = count("platform_run");
        for (String value : List.of("-1", "31", "abc", "1.5")) {
            call(post(runPath(alias)).param("waitSeconds", value).header("Idempotency-Key", key()).content("{\"input\":{}}"), 400);
        }
        assertThat(count("platform_run")).isEqualTo(before);
        MvcResult immediate = raw(post(runPath(alias)).param("waitSeconds", "0")
                .header("Idempotency-Key", key()).content("{\"input\":{}}"));
        assertThat(immediate.getRequest().isAsyncStarted()).isFalse();
        assertThat(immediate.getResponse().getStatus()).isEqualTo(201);
        assertThat(count("platform_run")).isEqualTo(before + 1);
    }

    @Test void historicalRoundedInputAndHashAreNotRewrittenOrMistakenForPreciseInput() throws Exception {
        String alias = key(); bind(deploymentId, alias, 201); ready();
        String operation = key();
        JsonNode historical = run(deploymentId, alias, true, operation, "1.2345678901234567", 201);
        String beforeHash = jdbc.queryForObject("SELECT request_hash FROM platform_run WHERE id=?", String.class, id(historical));
        for (boolean uuid : List.of(false, true)) {
            run(deploymentId, alias, uuid, operation, "1.234567890123456789", 409);
            assertThat(run(deploymentId, alias, uuid, operation, "1.2345678901234567", 200)).isEqualTo(historical);
        }
        assertThat(jdbc.queryForObject("SELECT request_hash FROM platform_run WHERE id=?", String.class, id(historical))).isEqualTo(beforeHash);
        assertThat(jdbc.queryForObject("SELECT input::text FROM platform_run WHERE id=?", String.class, id(historical))).isEqualTo("1.2345678901234567");
        assertOneDispatch(id(historical));
    }

    @Test void unboundLegacyDeploymentStillRunsByUuidAndCanBindWithoutAdmissionBackfill() throws Exception {
        UUID agent = id(call(post("/api/v1/agents").content("{\"name\":\"" + key() + "\",\"owner\":\"legacy\"}"), 201));
        UUID version = id(call(post("/api/v1/agents/" + agent + "/versions").content("""
            {"version":"v1","artifactUri":"file:///offline/sample","digest":"%s","manifest":{}}
            """.formatted(PublicationFixtures.CODE)), 201));
        UUID legacy = id(call(post("/api/v1/deployments").content("""
            {"name":"%s","agentVersionId":"%s","runtimeId":"%s","configuration":{}}
            """.formatted(key(), version, runtimeId)), 201));
        assertThat(call(get(bindingPath(legacy)), 200).get("invocationKey").isNull()).isTrue();
        String operation = key(), alias = key();
        JsonNode first = run(legacy, alias, true, operation, "null", 201);
        bind(legacy, alias, 201);
        assertThat(run(legacy, alias, false, operation, "null", 200)).isEqualTo(first);
        run(legacy, alias, false, key(), "true", 201);
        call(get("/api/v1/deployments/" + legacy + "/admission"), 404);
        assertOneDispatch(id(first));
    }

    @Test void additiveMigrationFromV5PreservesLegacyDeploymentAndBindingOnReconnect() throws Exception {
        String schema = "upgrade_" + UUID.randomUUID().toString().replace("-", "");
        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()).schemas(schema).target("5").load().migrate();
        UUID id = UUID.randomUUID();
        try (var conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()); var statement = conn.createStatement()) {
            statement.execute("SET search_path TO " + schema);
            statement.execute("INSERT INTO deployment(id,name,created_at,updated_at) VALUES ('" + id + "','old-deployment',now(),now())");
        }
        var flyway = Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()).schemas(schema).target("6").load();
        assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
        try (var conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()); var statement = conn.createStatement()) {
            statement.execute("SET search_path TO " + schema);
            try (var row = statement.executeQuery("SELECT count(*) FROM deployment_invocation_key")) { row.next(); assertThat(row.getInt(1)).isZero(); }
            statement.execute("INSERT INTO deployment_invocation_key VALUES ('" + id + "','old-stable',now())");
        }
        assertThat(flyway.migrate().migrationsExecuted).isZero();
        try (var conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()); var statement = conn.createStatement();
             var row = statement.executeQuery("SELECT d.name,k.invocation_key FROM " + schema + ".deployment d JOIN " + schema + ".deployment_invocation_key k ON k.deployment_id=d.id")) {
            assertThat(row.next()).isTrue(); assertThat(row.getString(1)).isEqualTo("old-deployment"); assertThat(row.getString(2)).isEqualTo("old-stable");
        }
    }

    private UUID deploy() throws Exception {
        return id(call(post("/api/v1/deployments").header("Idempotency-Key", key()).content("""
            {"name":"%s","agentVersionId":"%s","runtimeId":"%s","configuration":{"policyId":"fixture","policyVersion":1,"timeoutMs":1000,"maxOutputTokens":128}}
            """.formatted(UUID.randomUUID(), versionId, runtimeId)), 201));
    }
    private void ready() { assertThat(worker.tick()).isEqualTo(DeploymentAdmissionWorker.Outcome.OBSERVED); }
    private JsonNode bind(UUID id, String key, int status) throws Exception {
        return call(put(bindingPath(id)).content(json.writeValueAsString(Map.of("invocationKey", key))), status);
    }
    private void assertRace(UUID a, String ka, UUID b, String kb, int one, int two) throws Exception {
        var barrier = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> { barrier.await(); return raw(put(bindingPath(a)).content(json.writeValueAsString(Map.of("invocationKey", ka)))); });
            var second = executor.submit(() -> { barrier.await(); return raw(put(bindingPath(b)).content(json.writeValueAsString(Map.of("invocationKey", kb)))); });
            assertThat(List.of(first.get(10, TimeUnit.SECONDS).getResponse().getStatus(), second.get(10, TimeUnit.SECONDS).getResponse().getStatus())).containsExactlyInAnyOrder(one, two);
        }
    }
    private JsonNode run(UUID id, String alias, boolean uuid, String operation, String input, int status) throws Exception {
        MvcResult result = rawRun(id, alias, uuid, operation, input);
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString()).isEqualTo(status);
        return parse(result);
    }
    private MvcResult rawRun(UUID id, String alias, boolean uuid, String operation, String input) throws Exception {
        return raw(post(uuid ? "/api/v1/runs" : runPath(alias)).header("Idempotency-Key", operation)
                .content(uuid ? "{\"deploymentId\":\"" + id + "\",\"input\":" + input + "}" : "{\"input\":" + input + "}"));
    }
    private JsonNode call(MockHttpServletRequestBuilder request, int status) throws Exception {
        MvcResult result = raw(request);
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString()).isEqualTo(status);
        return parse(result);
    }
    private MvcResult raw(MockHttpServletRequestBuilder request) throws Exception {
        request.header("Authorization", "Bearer invocation-user-fixture");
        if (request.buildRequest(new org.springframework.mock.web.MockServletContext()).getContentType() == null) request.contentType("application/json");
        return mvc.perform(request).andReturn();
    }
    private JsonNode parse(MvcResult result) throws Exception {
        return io.ecochain.weaver.platform.infrastructure.json.RunInputJson.reader(json)
                .readTree(result.getResponse().getContentAsString());
    }
    private long count(String table) { return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class); }
    private long bindingAudits(UUID id) { return jdbc.queryForObject("SELECT count(*) FROM audit_record WHERE action='deployment.invocation-key-bound' AND resource_id=?", Long.class, id.toString()); }
    private void assertOneDispatch(UUID run) {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM platform_run WHERE id=?", Long.class, run)).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_event WHERE aggregate_id=? AND event_type='run.dispatch'", Long.class, run)).isOne();
    }
    private static UUID id(JsonNode value) { return UUID.fromString(value.path("id").asText()); }
    private static String key() { return "k-" + UUID.randomUUID(); }
    private static String bindingPath(UUID id) { return "/api/v1/deployments/" + id + "/invocation-key"; }
    private static String runPath(String key) { return "/api/v1/deployments/by-key/" + key + "/runs"; }
}
