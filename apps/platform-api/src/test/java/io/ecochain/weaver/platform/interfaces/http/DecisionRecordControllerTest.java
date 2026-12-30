package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.databind.json.JsonMapper;
import io.ecochain.weaver.platform.infrastructure.security.RoleAuthorizer;
import io.ecochain.weaver.platform.infrastructure.security.SpringIdentityProvider;
import io.ecochain.weaver.platform.records.DecisionRecordStore;
import io.ecochain.weaver.platform.records.InMemoryDecisionRecords;
import io.ecochain.weaver.platform.records.JdbcDecisionRecords;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DecisionRecordControllerTest {
    private static final String BASE = "/api/v1/decision-records";
    private static final String ITEM = BASE + "/D";
    private static final String EVENTS = ITEM + "/events";
    private static final String CREATE = "{\"id\":\"D\",\"input\":\"  {\\\"n\\\":1.00}\\r\\n\"}";
    private static final String DIRECT = """
            {"key":"keep","kind":"adoption","payload":{"decision":"keep"}}
            """;
    private static final JsonMapper JSON = new JsonMapper();

    private final InMemoryDecisionRecords store = new InMemoryDecisionRecords();
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        authenticate("ROLE_PLATFORM_USER");
        mvc = controller(store, "S");
    }

    @AfterEach
    void clearIdentity() {
        SecurityContextHolder.clearContext();
    }

    private static void authenticate(String role) {
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                "subject", null, List.of(new SimpleGrantedAuthority(role))));
    }

    private static MockMvc controller(DecisionRecordStore records, String system) {
        var authorizer = new RoleAuthorizer(new SpringIdentityProvider());
        return MockMvcBuilders.standaloneSetup(new DecisionRecordController(records, authorizer, system))
                .setControllerAdvice(new ApiExceptionHandler(), new DecisionRecordExceptionAdvice()).build();
    }

    @Test
    void checksPlatformRoleAndDeploymentScopeBeforeParsingOrStorage() throws Exception {
        var records = mock(DecisionRecordStore.class);
        assertDenied(controller(records, ""));
        assertDenied(controller(records, "  "));
        var configured = controller(records, "S");
        authenticate("ROLE_INVOKER");
        assertDenied(configured);
        SecurityContextHolder.clearContext();
        assertDenied(configured);
        verifyNoInteractions(records);
    }

    private static void assertDenied(MockMvc denied) throws Exception {
        for (var request : List.of(get(BASE), get(ITEM), post(BASE), post(EVENTS))) {
            denied.perform(request.contentType(MediaType.APPLICATION_JSON).content("malformed"))
                    .andExpect(status().isForbidden());
        }
    }

    @Test
    void createsWithoutRunAndKeepsEvidenceBoundToItsOriginalChoice() throws Exception {
        create();
        mvc.perform(post(BASE).contentType(MediaType.APPLICATION_JSON).content(CREATE))
                .andExpect(status().isConflict()).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        append(DIRECT, true);
        String actual = """
                {"key":"seen","kind":"actual","payload":{"adoptionKey":"keep","result":"a1"}}
                """;
        append(actual, true);
        append(actual, false);
        mvc.perform(post(EVENTS).contentType(MediaType.APPLICATION_JSON).content(actual.replace("a1", "different")))
                .andExpect(status().isConflict()).andExpect(content().string(not(containsString("different"))));
        append("""
                {"key":"next","kind":"adoption","payload":{"decision":"change","supersedesSelectionId":"keep"}}
                """, true);
        append("""
                {"key":"fix","kind":"correction","payload":{"correctsKey":"seen","result":"a2"}}
                """, true);
        append("""
                {"key":"note","kind":"evidence","payload":{"referenceKey":"fix","content":" note\\n"}}
                """, true);
        mvc.perform(get(ITEM)).andExpect(status().isOk())
                .andExpect(jsonPath("$.input").value("  {\"n\":1.00}\r\n"))
                .andExpect(jsonPath("$.events.length()").value(5))
                .andExpect(jsonPath("$.events[1].payload.adoptionKey").value("keep"))
                .andExpect(jsonPath("$.events[1].payload.result").value("a1"))
                .andExpect(jsonPath("$.events[3].payload.correctsKey").value("seen"))
                .andExpect(jsonPath("$.events[4].payload.content").value(" note\n"))
                .andExpect(jsonPath("$.effectiveSelectionId").value("next"));
        mvc.perform(get(BASE)).andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
    }

    @Test
    void keepsScopesSeparateAndRejectsClientSuppliedScopeOnEveryRoute() throws Exception {
        create();
        var other = controller(store, "T");
        other.perform(get(ITEM)).andExpect(status().isNotFound());
        other.perform(post(EVENTS).contentType(MediaType.APPLICATION_JSON).content(DIRECT))
                .andExpect(status().isNotFound());
        for (var request : List.of(get(BASE), get(ITEM), post(BASE), post(EVENTS))) {
            other.perform(request.param("businessSystemId", "S").contentType(MediaType.APPLICATION_JSON).content(CREATE))
                    .andExpect(status().isBadRequest());
        }
        other.perform(post(BASE).contentType(MediaType.APPLICATION_JSON)
                .content("{\"id\":\"D\",\"input\":\"x\",\"businessSystemId\":\"S\"}"))
                .andExpect(status().isBadRequest());
        other.perform(post(BASE).contentType(MediaType.APPLICATION_JSON).content(CREATE)).andExpect(status().isCreated());
        other.perform(post(EVENTS).contentType(MediaType.APPLICATION_JSON).content(DIRECT)).andExpect(status().isOk());
        mvc.perform(get(ITEM)).andExpect(jsonPath("$.events").isEmpty());
    }

    @Test
    void filtersOneCandidateAndResolvesOnlyAnExplicitCompleteChain() throws Exception {
        create();
        String original = "  original\r\n";
        String digest = "a".repeat(64);
        append(report("R1", "v1", Map.of("content", original), true), true);
        append(report("R2", "v2", Map.of("digest", digest), false), true);
        assertUnresolved("NONE");
        append("""
                {"key":"s2","kind":"adoption","payload":{"decision":"second","supersedesSelectionId":"s1",
                 "candidate":{"calculationId":"R2","candidateId":"B","modelVersion":"v2"}}}
                """, true);
        assertUnresolved("CONFLICT");
        append("""
                {"key":"s1","kind":"adoption","payload":{"decision":"first",
                 "candidate":{"calculationId":"R1","candidateId":"B","modelVersion":"v1"}}}
                """, true);
        mvc.perform(get(BASE).param("calculationId", "R2").param("candidateId", "B").param("modelVersion", "v2")
                        .param("recommended", "false").param("adopted", "true"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].selectionStatus").value("EFFECTIVE"))
                .andExpect(jsonPath("$[0].effectiveSelectionId").value("s2"))
                .andExpect(jsonPath("$[0].events[0].runId").value("run-R1"))
                .andExpect(jsonPath("$[0].events[0].payload.source.content").value(original))
                .andExpect(jsonPath("$[0].events[1].payload.source.digest").value(digest))
                .andExpect(jsonPath("$[0].events[2].payload.supersedesSelectionId").value("s1"))
                .andExpect(jsonPath("$[0].candidatesWithoutOriginal[0].calculationId").value("R2"));
        mvc.perform(get(BASE).param("candidateId", "B").param("recommended", "true").param("adopted", "true"))
                .andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
        mvc.perform(get(BASE).param("calculationId", "R1").param("modelVersion", "v2"))
                .andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
        append(DIRECT, true);
        assertUnresolved("CONFLICT");
    }

    @Test
    void rejectsAmbiguousBodiesInvalidReferencesAndNonSingleValuedFilters() throws Exception {
        create();
        for (var body : List.of("null", "[]", DIRECT + "{}", DIRECT.replace("\"keep\"}", "\"keep\",\"decision\":\"x\"}"),
                DIRECT.replace("\"decision\"", "\"businessSystemId\":\"T\",\"decision\""),
                DIRECT.replace("\"decision\"", "\"unknown\""), DIRECT.replace("adoption", "unsupported"),
                DIRECT.replace("\"decision\":\"keep\"", "\"decision\":\"\\u0000\""),
                "{\"key\":\"x\",\"kind\":\"actual\",\"payload\":{\"adoptionKey\":\"missing\",\"result\":\"a\"}}")) {
            mvc.perform(post(EVENTS).contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(post(EVENTS).contentType(MediaType.APPLICATION_JSON).content(new byte[]{(byte) 0xff}))
                .andExpect(status().isBadRequest());
        mvc.perform(get(BASE).param("adopted", "true", "false")).andExpect(status().isBadRequest());
        mvc.perform(get(BASE).param("adopted", "unknown")).andExpect(status().isBadRequest());
        mvc.perform(get(ITEM)).andExpect(jsonPath("$.events").isEmpty());
    }

    @Test
    void rejectsBodiesOnReadsAndInvalidOriginalTextBeforeWriting() throws Exception {
        create();
        for (String route : List.of(BASE, ITEM)) {
            mvc.perform(get(route).contentType(MediaType.APPLICATION_JSON).content("{\"businessSystemId\":\"T\"}"))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(post(EVENTS).contentType(MediaType.APPLICATION_JSON)
                        .content(DIRECT.replace("\"decision\":\"keep\"", "\"decision\":\"\\ud800\"")))
                .andExpect(status().isBadRequest());
        mvc.perform(post(EVENTS).contentType(MediaType.APPLICATION_JSON)
                        .content(DIRECT.replace("\"decision\":\"keep\"", "\"decision\":\"" + "x".repeat(4 * 1024 * 1024) + "\"")))
                .andExpect(status().isBadRequest());
        mvc.perform(get(ITEM)).andExpect(status().isOk()).andExpect(jsonPath("$.events").isEmpty());
    }

    @Test
    void concealsDatabaseDiagnostics() throws Exception {
        var source = mock(DataSource.class);
        when(source.getConnection()).thenThrow(new SQLException("private diagnostic"));
        controller(new JdbcDecisionRecords(source), "S").perform(get(ITEM))
                .andExpect(status().isInternalServerError())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(content().string(not(containsString("private diagnostic"))));
    }

    private void create() throws Exception {
        mvc.perform(post(BASE).contentType(MediaType.APPLICATION_JSON).content(CREATE))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.id").value("D"))
                .andExpect(jsonPath("$.selectionStatus").value("NONE"))
                .andExpect(jsonPath("$.effectiveSelectionId").hasJsonPath())
                .andExpect(jsonPath("$.effectiveSelectionId").value(nullValue()))
                .andExpect(jsonPath("$.businessSystemId").doesNotHaveJsonPath());
    }

    private void append(String body, boolean inserted) throws Exception {
        mvc.perform(post(EVENTS).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.appended").value(inserted));
    }

    private void assertUnresolved(String status) throws Exception {
        mvc.perform(get(ITEM)).andExpect(jsonPath("$.selectionStatus").value(status))
                .andExpect(jsonPath("$.effectiveSelectionId").value(nullValue()));
        for (String value : List.of("true", "false")) {
            mvc.perform(get(BASE).param("adopted", value)).andExpect(jsonPath("$").isEmpty());
        }
        mvc.perform(get(BASE).param("candidateId", "B")).andExpect(jsonPath("$.length()").value(1));
    }

    private static String report(String id, String version, Map<String, String> source, boolean recommended)
            throws Exception {
        var candidate = Map.of("candidateId", "B", "prediction", "p", "recommended", recommended);
        var payload = Map.of("calculationId", id, "modelVersion", version, "source", source, "candidates", List.of(candidate));
        return JSON.writeValueAsString(Map.of("key", id, "runId", "run-" + id, "kind", "report", "payload", payload));
    }
}
