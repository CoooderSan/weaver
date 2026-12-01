package io.ecochain.weaver.platform.infrastructure.runtime.pi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.application.publication.WeaverCanonicalJson;
import io.ecochain.weaver.platform.application.pool.ConversationStickyService;
import io.ecochain.weaver.platform.application.runtime.RuntimeAdmissionGate;
import io.ecochain.weaver.platform.application.runtime.RuntimeDispatchSnapshotPort;
import io.ecochain.weaver.platform.application.runtime.RuntimeRunGateway;
import io.ecochain.weaver.platform.domain.model.Run;
import io.ecochain.weaver.platform.domain.model.RunStatus;
import io.ecochain.weaver.platform.domain.repository.OutboxRepository;
import io.ecochain.weaver.platform.domain.repository.PlatformRepository;
import io.ecochain.weaver.platform.domain.repository.RunRepository;
import io.ecochain.weaver.platform.infrastructure.runtime.RunDispatcher;
import io.ecochain.weaver.platform.infrastructure.runtime.RoutingRuntimeExecutionStrategy;
import io.ecochain.weaver.platform.support.PostgresTestSupport;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * End-to-end: the real control plane dispatches a persisted Run to the real pi-durable host
 * process, the host runs it, and its callbacks land on the real platform endpoints.
 *
 * <p>This is the seam the unit tests cannot cover: two processes, one HTTP contract, the
 * platform's own journal and the host's own storage. Admission is stubbed OPEN because it is
 * M0's separate concern; everything else is production code.</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "weaver.platform.dispatcher.enabled=false",
        "weaver.platform.admission.worker-enabled=false",
        "weaver.platform.pi.enabled=false",
        "weaver.platform.local.user-token=e2e-user-token",
        "weaver.platform.local.runtime-token=e2e-runtime-token",
        "weaver.platform.local.platform-token=e2e-runtime-token",
})
@ActiveProfiles("local")
class PiDurableHostEndToEndIT {
    private static final UUID RUNTIME = UUID.randomUUID();
    private static final String RELEASE = "sha256:" + "b".repeat(64);
    private static final String COMPOSITION = "e2e-composition";
    private static final String POLICY_ID = "e2e-policy";
    private static final String PLATFORM_TOKEN = "e2e-runtime-token";
    /** Surefire runs from apps/platform-api, so the host is addressed from the repository root. */
    private static final Path REPOSITORY = Path.of(System.getProperty("user.dir")).toAbsolutePath()
            .getParent().getParent();
    private static final String NODE = System.getenv().getOrDefault("NODE_BIN", "/usr/local/bin/node");

    private static com.sun.net.httpserver.HttpServer provider;
    private static final java.util.List<String> modelRequests = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
    private static Process host;
    private static Path hostData;
    private static int hostPort;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        PostgresTestSupport.register(registry);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired RunRepository runs;
    @Autowired OutboxRepository outbox;
    @Autowired PlatformRepository platform;
    @Autowired RuntimeDispatchSnapshotPort snapshots;
    @LocalServerPort int platformPort;
    @Autowired io.ecochain.weaver.platform.application.admission.DeploymentAdmissionWorker admissionWorker;

    @BeforeAll
    static void startHost() throws Exception {
        Assumptions.assumeTrue(PostgresTestSupport.available(), "needs Docker or WEAVER_TEST_PG_URL");
        startProvider();
        hostPort = freePort();
        hostData = Files.createTempDirectory("pi-durable-e2e-");
        var builder = new ProcessBuilder(NODE, "src/host.mjs");
        builder.directory(REPOSITORY.resolve("tools/pi-durable-host-admission").toFile());
        builder.environment().putAll(System.getenv());
        builder.environment().put("PORT", Integer.toString(hostPort));
        builder.environment().put("WEAVER_PLATFORM_TOKEN", PLATFORM_TOKEN);
        builder.environment().put("WEAVER_RUNTIME_ID", RUNTIME.toString());
        // A loopback provider keeps the assertion on the request the model actually receives,
        // which is deterministic; vendor behaviour is covered by the real-model smokes.
        builder.environment().put("WEAVER_MODEL_MODE", "loopback");
        builder.environment().put("WEAVER_LOOPBACK_BASE_URL",
                "http://127.0.0.1:" + provider.getAddress().getPort() + "/v1");
        builder.environment().put("WEAVER_DATA_DIR", hostData.toString());
        builder.environment().put("WEAVER_RUNTIME_RELEASE_DIGEST", RELEASE);
        builder.environment().put("WEAVER_COMPOSITION_ID", COMPOSITION);
        builder.environment().put("WEAVER_POLICY_ID", POLICY_ID);
        builder.redirectErrorStream(true);
        builder.redirectOutput(hostData.resolve("host.log").toFile());
        host = builder.start();
        awaitHealthy();
    }

    private static void startProvider() throws IOException {
        provider = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext("/v1/chat/completions", exchange -> {
            modelRequests.add(new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            String chunk = "{\"id\":\"1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"loopback-1\","
                    + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"loopback answer\"},"
                    + "\"finish_reason\":null}]}";
            String done = "{\"id\":\"1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"loopback-1\","
                    + "\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}";
            byte[] body = ("data: " + chunk + "\n\ndata: " + done + "\n\ndata: [DONE]\n\n")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("content-type", "text/event-stream");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        provider.start();
    }

    @AfterAll
    static void stopHost() {
        if (provider != null) provider.stop(0);
        if (host != null) {
            host.destroy();
            try {
                host.waitFor(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            if (host.isAlive()) host.destroyForcibly();
        }
    }

    private static final String AGENT_MARKER = "AGENT-E2E-MARKER-7788";

    @Test
    void runsTheAdmittedAgentAndItsPromptReachesTheModel() throws IOException {
        UUID conversation = UUID.randomUUID();
        var document = agentDocument("Always begin every answer with the token " + AGENT_MARKER + ".");
        String digest = WeaverCanonicalJson.digest(document.value());
        Seed seed = seed("who are you", conversation, digest);
        admitAgent(document.canonical(), digest);
        dispatch();

        assertSucceeded(seed.runId());

        // The marker lives in the agent document, never in the Run input: seeing it in the model
        // request proves the host ran the admitted agent instead of only the model.
        assertThat(modelRequests).isNotEmpty();
        assertThat(String.join("\n", modelRequests)).contains(AGENT_MARKER);
    }

    @Test
    void dispatchesTwoTurnsOnOneConversationThroughTheHostAndPersistsTheCallbacks() throws IOException {
        UUID conversation = UUID.randomUUID();
        Seed first = seed("first turn", conversation);
        dispatch();

        assertSucceeded(first.runId());

        // The host stored this turn under the conversation the platform asked for, which is
        // what makes the next turn see its context instead of starting from nothing.

        List<String> eventTypes = jdbc.queryForList(
                "SELECT event_type FROM run_event WHERE run_id=? ORDER BY cursor", String.class, first.runId());
        assertThat(eventTypes).contains("run.started", "run.completed");
        assertThat(eventTypes.getFirst()).isEqualTo("run.started");
        assertThat(eventTypes.getLast()).isEqualTo("run.completed");

        // The host stored this turn under the conversation the platform asked for, which is
        // what makes the next turn see its context instead of starting from nothing.
        assertThat(Files.exists(hostData.resolve("conversations").resolve(conversation + ".sqlite"))).isTrue();

        Seed second = seed("second turn", conversation);
        dispatch();
        Run secondSettled = awaitTerminal(second.runId(), Duration.ofSeconds(90));
        assertThat(secondSettled.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(platform.findRunResult(second.runId())).isPresent();
        assertThat(first.runId()).isNotEqualTo(second.runId());
    }


    @Test
    void publishesAnAgentForThisRuntimeThroughThePublicApi() throws Exception {
        ensureRuntime();
        // No SQL seeding for the publication itself: register the agent, publish a declarative
        // version, and let the platform admit it against the catalog this host advertises.
        String agentId = postJson("/api/v1/agents",
                "{\"name\":\"e2e-agent-" + UUID.randomUUID() + "\",\"description\":\"e2e\",\"owner\":\"e2e\"}")
                .path("id").asText();
        var definition = json.createObjectNode();
        definition.put("prompt", "Always answer with the token " + AGENT_MARKER + ".");
        definition.set("tools", json.createArrayNode());
        definition.set("inputSchema", emptyObjectSchema());
        definition.set("outputSchema", emptyObjectSchema());
        String definitionJson = json.writeValueAsString(definition);
        // The catalog digest is whatever the runtime advertises; publishing must accept it.
        String catalogDigest = catalogDigest();
        String body = "{\"version\":\"1.0." + Math.abs(UUID.randomUUID().hashCode() % 1000) + "\","
                + "\"source\":{\"kind\":\"declarative\",\"runtimeId\":\"" + RUNTIME + "\","
                + "\"compositionId\":\"" + COMPOSITION + "\",\"runtimeReleaseDigest\":\"" + RELEASE + "\","
                + "\"catalogDigest\":\"" + catalogDigest + "\",\"definition\":" + definitionJson + "}}";
        var version = postJson("/api/v1/agents/" + agentId + "/publications", body);
        assertThat(version.path("digest").asText()).startsWith("sha256:");
        assertThat(version.path("artifactUri").asText()).isEqualTo("weaver-agent-data:" + version.path("digest").asText());
    }

    /** The protocol's object schema is closed: properties required, additionalProperties false. */
    private com.fasterxml.jackson.databind.node.ObjectNode emptyObjectSchema() {
        var schema = json.createObjectNode();
        schema.put("type", "object");
        schema.set("properties", json.createObjectNode());
        schema.set("required", json.createArrayNode());
        schema.put("additionalProperties", false);
        return schema;
    }


    @Test
    void deploysThePublishedVersionThroughThePublicApi() throws Exception {
        ensureRuntime();
        String agentId = postJson("/api/v1/agents",
                "{\"name\":\"e2e-deploy-" + UUID.randomUUID() + "\",\"description\":\"e2e\",\"owner\":\"e2e\"}")
                .path("id").asText();
        var definition = json.createObjectNode();
        definition.put("prompt", "Answer with the token " + AGENT_MARKER + ".");
        definition.set("tools", json.createArrayNode());
        definition.set("inputSchema", emptyObjectSchema());
        definition.set("outputSchema", emptyObjectSchema());
        var version = postJson("/api/v1/agents/" + agentId + "/publications",
                "{\"version\":\"2.0.0\",\"source\":{\"kind\":\"declarative\",\"runtimeId\":\"" + RUNTIME + "\","
                        + "\"compositionId\":\"" + COMPOSITION + "\",\"runtimeReleaseDigest\":\"" + RELEASE + "\","
                        + "\"catalogDigest\":\"" + catalogDigest() + "\",\"definition\":" + definition + "}}");

        var deployment = postJson("/api/v1/deployments",
                "{\"name\":\"e2e-deployment-" + UUID.randomUUID() + "\",\"agentVersionId\":\""
                        + version.path("id").asText() + "\",\"runtimeId\":\"" + RUNTIME + "\","
                        + "\"configuration\":{\"policyId\":\"" + POLICY_ID + "\",\"policyVersion\":1,"
                        + "\"timeoutMs\":60000,\"maxOutputTokens\":1024}}");
        String deploymentId = deployment.path("id").asText();
        assertThat(deploymentId).isNotBlank();

        // Admit the revision, then run it — still through the public API, no seeded Run.
        for (int attempt = 0; attempt < 60 && !admitted(deploymentId); attempt++) {
            admissionWorker.tick();
            LockSupport.parkNanos(Duration.ofMillis(100).toNanos());
        }
        assertThat(admitted(deploymentId)).withFailMessage("deployment was never admitted").isTrue();

        var run = postJson("/api/v1/runs",
                "{\"deploymentId\":\"" + deploymentId + "\",\"input\":{}}");
        String runId = run.path("id").asText();
        assertThat(runId).isNotBlank();

        // The dev composition seals the execution binding for revisions of this runtime; without
        // it the dispatcher routes to the legacy gateway and the Run is never executed.
        new PiRuntimeDevelopmentConfiguration.PiDevelopmentExecutionBindingInitializer(jdbc, RUNTIME);
        dispatcher().dispatchPending();
        assertSucceeded(UUID.fromString(runId));
    }

    private boolean admitted(String deploymentId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM deployment_admission_job j JOIN deployment_admission_bundle b "
                        + "ON b.revision_id=j.revision_id WHERE b.deployment_id=? AND j.status='READY')",
                Boolean.class, UUID.fromString(deploymentId)));
    }

    private io.ecochain.weaver.platform.infrastructure.runtime.RunDispatcher dispatcher() {
        var transport = new PiRuntimeHttpTransport(json, URI.create("http://127.0.0.1:" + hostPort),
                URI.create("http://127.0.0.1:" + platformPort), PLATFORM_TOKEN,
                Duration.ofSeconds(2), Duration.ofSeconds(5), true);
        var registration = PiRuntimeGatewayProvider.developmentHttpHostRegistration(
                RUNTIME::equals, transport, RUNTIME, Duration.ofSeconds(30), Duration.ofSeconds(10));
        var strategy = new RoutingRuntimeExecutionStrategy(mock(RuntimeRunGateway.class),
                List.of(new PiRuntimeExecutionPort(registration)));
        return new io.ecochain.weaver.platform.infrastructure.runtime.RunDispatcher(
                runs, outbox, platform, snapshots, strategy, json, Clock.systemUTC(), openAdmission(),
                passthroughSticky(), Duration.ofSeconds(30), Duration.ofSeconds(30), 10);
    }

    private String catalogDigest() throws Exception {
        var response = java.net.http.HttpClient.newHttpClient().send(
                java.net.http.HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + hostPort + "/runtime/v1/catalog"))
                        .header("Authorization", "Bearer " + PLATFORM_TOKEN).build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        return json.readTree(response.body()).path("catalogDigest").asText();
    }

    private com.fasterxml.jackson.databind.JsonNode postJson(String path, String body) throws Exception {
        String key = UUID.randomUUID().toString();
        var request = java.net.http.HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + platformPort + path))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer e2e-user-token")
                .header("Idempotency-Key", key)
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body))
                .build();
        var response = java.net.http.HttpClient.newHttpClient().send(request,
                java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode())
                .withFailMessage("%s -> %s %s", path, response.statusCode(), response.body())
                .isBetween(200, 201);
        return json.readTree(response.body());
    }


    private record Seed(UUID runId, UUID runtimeId, UUID deploymentId, UUID revisionId, UUID agentVersionId) {}

    private Seed seed(String text, UUID conversation) {
        return seed(text, conversation, "sha256:" + "a".repeat(64));
    }

    private Seed seed(String text, UUID conversation, String artifactDigest) {
        UUID agent = UUID.randomUUID();
        UUID version = UUID.randomUUID();
        UUID deployment = UUID.randomUUID();
        UUID revision = UUID.randomUUID();
        UUID run = UUID.randomUUID();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        OffsetDateTime databaseNow = now.atOffset(ZoneOffset.UTC);
        String artifact = artifactDigest;
        String release = "sha256:" + "b".repeat(64);

        jdbc.update("""
                INSERT INTO runtime_registration(id,name,adapter_version,endpoint,capabilities,studio_metadata,
                  health,last_heartbeat_at,created_at,updated_at)
                VALUES (?,?,'pi-durable-1.3.0',?,'[]','{}','healthy',NULL,?,?)
                ON CONFLICT (id) DO NOTHING
                """, RUNTIME, "pi-durable-e2e-" + RUNTIME, "http://127.0.0.1:" + hostPort, databaseNow, databaseNow);
        jdbc.update("INSERT INTO agent_definition VALUES (?,?,'','native-fixture',?,?)",
                agent, "e2e-agent-" + agent, databaseNow, databaseNow);
        jdbc.update("""
                INSERT INTO agent_version(id,agent_id,version,artifact_uri,digest,manifest,created_at)
                VALUES (?,?,?,'weaver-agent-data:fixture',?,CAST(? AS jsonb),?)
                """, version, agent, version.toString(), artifact,
                "{\"runtimeReleaseDigest\":\"" + release + "\",\"kind\":\"agent-data\"}", databaseNow);
        jdbc.update("INSERT INTO deployment(id,name,created_at,updated_at) VALUES (?,?,?,?)",
                deployment, "e2e-deployment-" + deployment, databaseNow, databaseNow);
        jdbc.update("""
                INSERT INTO deployment_revision(id,deployment_id,revision,agent_version_id,runtime_id,configuration,created_at)
                VALUES (?,?,1,?,?,'{}',?)
                """, revision, deployment, version, RUNTIME, databaseNow);
        jdbc.update("UPDATE deployment SET active_revision_id=? WHERE id=?", revision, deployment);
        new PiRuntimeDevelopmentConfiguration.PiDevelopmentExecutionBindingInitializer(jdbc, RUNTIME);

        jdbc.update("""
                INSERT INTO conversation(id,deployment_id,deployment_revision_id,agent_version_id,runtime_id,
                  created_by,create_key,create_hash,status,created_at,last_active_at)
                VALUES (?,?,?,?,?,'e2e',?,?,'ACTIVE',?,?)
                ON CONFLICT (id) DO NOTHING
                """, conversation, deployment, revision, version, RUNTIME, "e2e-" + conversation,
                "sha256:" + "c".repeat(64), databaseNow, databaseNow);

        String input = json.createObjectNode().put("message", text).toString();
        runs.createIdempotently(new Run(run, revision, version, RUNTIME, input, now),
                "pi-durable-e2e-" + run, run.toString());
        Long turnSeq = jdbc.queryForObject(
                "SELECT COALESCE(MAX(turn_seq),0)+1 FROM platform_run WHERE conversation_id=?",
                Long.class, conversation);
        jdbc.update("UPDATE platform_run SET conversation_id=?, turn_seq=? WHERE id=?",
                conversation, turnSeq, run);
        platform.enqueueDispatch(run, now.minusSeconds(1));
        return new Seed(run, RUNTIME, deployment, revision, version);
    }

    /** Only the runtime registration is seeded; everything publication needs comes from the host. */
    private void ensureRuntime() {
        OffsetDateTime now = Instant.now().atOffset(ZoneOffset.UTC);
        jdbc.update("""
                INSERT INTO runtime_registration(id,name,adapter_version,endpoint,capabilities,studio_metadata,
                  health,last_heartbeat_at,created_at,updated_at)
                VALUES (?,?,'pi-durable-1.3.0',?,'[]','{}','healthy',NULL,?,?)
                ON CONFLICT (id) DO NOTHING
                """, RUNTIME, "pi-durable-e2e-" + RUNTIME, "http://127.0.0.1:" + hostPort, now, now);
    }

    private record Document(com.fasterxml.jackson.databind.JsonNode value, String canonical) {}

    /** The admitted agent document, in the same canonical form publication stores. */
    private Document agentDocument(String prompt) {
        var document = json.createObjectNode();
        document.put("schemaVersion", 1);
        document.put("kind", "agent-data");
        document.put("runtimeReleaseDigest", "sha256:" + "b".repeat(64));
        document.put("compositionId", "e2e-composition");
        document.put("prompt", prompt);
        document.set("tools", json.createArrayNode());
        document.set("inputSchema", json.createObjectNode().put("type", "object"));
        document.set("outputSchema", json.createObjectNode().put("type", "object"));
        return new Document(document, WeaverCanonicalJson.serialize(document));
    }

    /** Records the published document the runtime is expected to execute. */
    private void admitAgent(String canonical, String digest) {
        jdbc.update("INSERT INTO agent_artifact_document(digest,document_canonical,created_at) VALUES (?,?,?) "
                        + "ON CONFLICT (digest) DO NOTHING",
                digest, canonical, Instant.now().atOffset(ZoneOffset.UTC));
    }

    private void dispatch() {
        var transport = new PiRuntimeHttpTransport(json, URI.create("http://127.0.0.1:" + hostPort),
                URI.create("http://127.0.0.1:" + platformPort), PLATFORM_TOKEN,
                Duration.ofSeconds(2), Duration.ofSeconds(5), true);
        var registration = PiRuntimeGatewayProvider.developmentHttpHostRegistration(
                RUNTIME::equals, transport, RUNTIME, Duration.ofSeconds(30), Duration.ofSeconds(10));
        var strategy = new RoutingRuntimeExecutionStrategy(mock(RuntimeRunGateway.class),
                List.of(new PiRuntimeExecutionPort(registration)));
        var dispatcher = new RunDispatcher(runs, outbox, platform, snapshots, strategy, json,
                Clock.systemUTC(), openAdmission(), passthroughSticky(), Duration.ofSeconds(30), Duration.ofSeconds(30), 10);
        dispatcher.dispatchPending();
    }

    private static RuntimeAdmissionGate openAdmission() {
        return new RuntimeAdmissionGate() {
            @Override
            public State state(UUID runtimeId) {
                return State.OPEN;
            }

            @Override
            public Optional<Acquisition> acquire(UUID runtimeId, UUID runId, long runFencingToken) {
                return Optional.of(new Acquisition(
                        new Capability(runtimeId, runId, runFencingToken, 1), true));
            }

            @Override
            public void settle(Capability capability, Settlement settlement) {
                // Admission is M0's concern; this harness only needs dispatch to proceed.
            }
        };
    }

    private Run assertSucceeded(UUID runId) throws IOException {
        Run settled = awaitTerminal(runId, Duration.ofSeconds(120));
        assertThat(settled.status())
                .withFailMessage("run %s settled as %s; events=%s", runId, settled.status(), events(runId))
                .isEqualTo(RunStatus.SUCCEEDED);
        var result = json.readTree(platform.findRunResult(runId).orElseThrow());
        assertThat(result.path("outcome").asText()).isEqualTo("succeeded");
        assertThat(result.path("artifacts").isArray()).isTrue();
        return settled;
    }

    private List<String> events(UUID runId) {
        return jdbc.queryForList("SELECT event_type || ':' || COALESCE(payload::text,'') FROM run_event "
                + "WHERE run_id=? ORDER BY cursor", String.class, runId);
    }

    private Run awaitTerminal(UUID runId, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            Run run = platform.findRun(runId).orElseThrow();
            if (run.status().isTerminal()) return run;
            LockSupport.parkNanos(Duration.ofMillis(50).toNanos());
        }
        throw new AssertionError("run did not settle: " + jdbc.queryForList(
                "SELECT event_type FROM run_event WHERE run_id=? ORDER BY cursor", String.class, runId));
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static void awaitHealthy() throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline) {
            try {
                var response = java.net.http.HttpClient.newHttpClient().send(
                        java.net.http.HttpRequest.newBuilder(
                                URI.create("http://127.0.0.1:" + hostPort + "/health")).build(),
                        java.net.http.HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) return;
            } catch (IOException | InterruptedException ignored) {
                // not up yet
            }
            LockSupport.parkNanos(Duration.ofMillis(100).toNanos());
        }
        throw new IllegalStateException("pi-durable host did not become ready: "
                + (Files.exists(hostData.resolve("host.log"))
                ? Files.readString(hostData.resolve("host.log")) : "no log"));
    }

    private static ConversationStickyService passthroughSticky() {
        ConversationStickyService sticky = org.mockito.Mockito.mock(ConversationStickyService.class);
        org.mockito.Mockito.when(sticky.applySticky(org.mockito.ArgumentMatchers.any()))
                .thenAnswer(invocation -> invocation.getArgument(0));
        return sticky;
    }
}
