package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.support.PostgresTestSupport;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "weaver.dsp.business-system-id=sample-system",
        "weaver.platform.dispatcher.enabled=false", "weaver.platform.admission.worker-enabled=false"
})
@ActiveProfiles("local")
@EnabledIf("databaseAvailable")
class DecisionRecordHttpIntegrationTest {
    private static final String USER = UUID.randomUUID().toString();
    private static final String RUNTIME = UUID.randomUUID().toString();
    private static final String ROOT = "/api/v1/decision-records";

    static boolean databaseAvailable() { return PostgresTestSupport.available(); }

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry p) {
        PostgresTestSupport.register(p);
        p.add("weaver.platform.local.user-token", () -> USER);
        p.add("weaver.platform.local.runtime-token", () -> RUNTIME);
        p.add("weaver.platform.local.platform-token", () -> "local-test-platform");
    }

    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    private final HttpClient http = HttpClient.newHttpClient();

    private JsonNode call(String path, Object body, int status) throws Exception {
        return call(URI.create("http://127.0.0.1:" + port + path), body, status);
    }

    private JsonNode call(URI uri, Object body, int status) throws Exception {
        var reply = send(uri, body);
        assertEquals(status, reply.statusCode(), "unexpected status on " + uri);
        return reply.body().isEmpty() ? json.nullNode() : json.readTree(reply.body());
    }

    private HttpResponse<String> send(URI uri, Object body) throws Exception {
        var req = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(10)).header("Authorization", "Bearer " + USER);
        if (body != null) req.header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        return http.send(req.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void assertRejectedByFirewall(URI uri, Object body) throws Exception {
        int code = send(uri, body).statusCode();
        assertTrue(code == 400 || code == 403, "firewall should reject " + uri + ", got " + code);
    }

    private URI item(String id) throws Exception {
        return new URI("http", null, "127.0.0.1", port, ROOT + "/" + id, null, null);
    }

    private URI events(String id) throws Exception {
        return new URI("http", null, "127.0.0.1", port, ROOT + "/" + id + "/events", null, null);
    }

    private static Object event(String key, String kind, Object payload) {
        return Map.of("key", key, "kind", kind, "payload", payload);
    }

    private static Object report(String calculation, String version, String prediction) {
        return event("report-" + calculation, "report", Map.of(
                "calculationId", calculation, "modelVersion", version, "source", Map.of("content", "original"),
                "candidates", List.of(Map.of("candidateId", "B", "prediction", prediction, "recommended", false))));
    }

    @Test
    void storeAndRecoverWithoutAgentOrConversation() throws Exception {
        String id = UUID.randomUUID().toString();
        var path = ROOT + "/" + id;
        var events = path + "/events";
        String input = " {\n  \"quantity\": 1.00\n}\n";
        var creation = Map.of("id", id, "input", input);
        var created = call(ROOT, creation, 201);
        assertEquals("NONE", created.path("selectionStatus").asText());
        assertEquals(input, created.path("input").asText());
        call(ROOT, creation, 409);
        call(events, report("R1-" + id, "v1", "A"), 200);
        call(events, report("R2-" + id, "v2", "B"), 200);
        var ref = Map.of("calculationId", "R1-" + id, "candidateId", "B", "modelVersion", "v1");
        var later = event("sel-2", "adoption", Map.of("decision", "selected", "candidate", ref,
                "supersedesSelectionId", "sel-1"));
        assertTrue(call(events, later, 200).path("appended").asBoolean());
        assertEquals("CONFLICT", call(path, null, 200).path("selectionStatus").asText());
        call(events, event("sel-1", "adoption", Map.of("decision", "stay")), 200);
        assertFalse(call(events, later, 200).path("appended").asBoolean(true));
        call(events, event("sel-1", "adoption", Map.of("decision", "different")), 409);
        call(events, event("fact", "actual", Map.of("adoptionKey", "sel-2", "result", "1")), 200);
        call(events, event("fix", "correction", Map.of("correctsKey", "fact", "result", "2")), 200);
        call(events, event("basis", "evidence", Map.of("referenceKey", "sel-2", "content", "sample")), 200);
        var saved = call(path, null, 200);
        assertEquals(7, saved.path("events").size());
        assertEquals("sel-2", saved.path("effectiveSelectionId").asText());
        assertEquals("1", saved.at("/events/4/payload/result").asText());
        assertEquals("2", saved.at("/events/5/payload/result").asText());
        assertEquals("EFFECTIVE", saved.path("selectionStatus").asText());
        assertEquals(1, call(ROOT + "?calculationId=R1-" + id + "&candidateId=B&modelVersion=v1&adopted=true",
                null, 200).size());
        assertTrue(call(ROOT + "?calculationId=R2-" + id + "&candidateId=B&modelVersion=v1",
                null, 200).isEmpty());
        assertEquals(saved, call(path, null, 200));
        assertEquals(7, jdbc.queryForObject("select count(*) from dsp_record_event where system_id=? and record_id=?",
                Integer.class, "sample-system", id));
    }

    @Test
    void preservesExistingRunReadAndRejectsUnscopedEvidence() throws Exception {
        var id = UUID.randomUUID().toString();
        call(ROOT + "/" + id, null, 404);
        call(ROOT, Map.of("id", id, "input", "demo", "businessSystemId", "other"), 400);
        call(ROOT + "?candidateId=B&candidateId=C", null, 400);
        assertTrue(call("/api/v1/runs?limit=1", null, 200).isObject());
    }

    @Test
    void rejectsLineAndParagraphSeparatorsOnCreateReadAndAppend() throws Exception {
        call(ROOT, Map.of("id", "A\u2028B", "input", "demo"), 400);
        call(ROOT, Map.of("id", "A\u2029B", "input", "demo"), 400);
        var evidence = event("k", "evidence", Map.of("content", "note"));
        assertRejectedByFirewall(item("A\u2028B"), null);
        assertRejectedByFirewall(events("A\u2028B"), evidence);
        assertRejectedByFirewall(item("A\u2029B"), null);
        assertRejectedByFirewall(events("A\u2029B"), evidence);
        String id = "A-._~" + UUID.randomUUID();
        assertEquals(id, call(ROOT, Map.of("id", id, "input", "demo"), 201).path("id").asText());
        assertEquals("NONE", call(item(id), null, 200).path("selectionStatus").asText());
        assertTrue(call(events(id), evidence, 200).path("appended").asBoolean());
        assertEquals(1, call(item(id), null, 200).path("events").size());
    }

    @Test
    void createLeavesRoomForAOneByteEventAndCandidateKey() throws Exception {
        // sample-system is 13 UTF-8 bytes; 2500 - 13 - 1 - 1 = 2485
        String max = "A".repeat(2485);
        String over = "A".repeat(2486);
        call(ROOT, Map.of("id", over, "input", "demo"), 400);
        assertEquals(max, call(ROOT, Map.of("id", max, "input", "demo"), 201).path("id").asText());
        var report = event("k", "report", Map.of(
                "calculationId", "c", "modelVersion", "v", "source", Map.of("content", "original"),
                "candidates", List.of(Map.of("candidateId", "x", "prediction", "p", "recommended", false))));
        assertTrue(call(events(max), report, 200).path("appended").asBoolean());
        assertEquals(1, call(item(max), null, 200).path("events").size());
        assertEquals(max, call(item(max), null, 200).path("id").asText());
    }

    @Test
    void flywayAppliesDecisionRecordsAfterV39Baseline() {
        String schema = "dsp_" + UUID.randomUUID().toString().replace("-", "");
        var dataSource = jdbc.getDataSource();
        assertNotNull(dataSource);
        Flyway.configure().dataSource(dataSource).schemas(schema).locations("classpath:db/migration")
                .target("39").load().migrate();
        var applied = Flyway.configure().dataSource(dataSource).schemas(schema)
                .locations("classpath:db/migration").target("42").load().migrate();
        assertEquals(1, applied.migrationsExecuted);
        assertEquals("42", jdbc.queryForObject(
                "select version from " + schema + ".flyway_schema_history order by installed_rank desc limit 1",
                String.class));
        assertEquals(1, jdbc.queryForObject(
                "select count(*) from information_schema.tables where table_schema=? and table_name='dsp_record'",
                Integer.class, schema));
    }
}
