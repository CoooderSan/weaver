package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.support.PostgresTestSupport;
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
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10)).header("Authorization", "Bearer " + USER);
        if (body != null) req.header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        var reply = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(status, reply.statusCode(), "unexpected status on " + path);
        return reply.body().isEmpty() ? json.nullNode() : json.readTree(reply.body());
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
}
