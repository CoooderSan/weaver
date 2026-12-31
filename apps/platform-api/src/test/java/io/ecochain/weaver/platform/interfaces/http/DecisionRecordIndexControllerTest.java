package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.ecochain.weaver.platform.application.security.Authorizer;
import io.ecochain.weaver.platform.application.security.UserIdentity;
import io.ecochain.weaver.platform.infrastructure.security.RoleAuthorizer;
import io.ecochain.weaver.platform.records.DecisionRecordStore;
import io.ecochain.weaver.platform.records.InMemoryDecisionRecords;
import io.ecochain.weaver.platform.records.RecordEvent;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Locale;
import java.util.Set;

import static io.ecochain.weaver.platform.records.RecordEvent.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DecisionRecordIndexControllerTest {
    private static final String BASE = "/api/v1/decision-records";
    private static final String INDEX = BASE + "/index/entries";
    private static final JsonMapper JSON = new JsonMapper();
    private final InMemoryDecisionRecords store = new InMemoryDecisionRecords();
    private final MockMvc mvc = controller(store, role("ROLE_PLATFORM_USER"), "S");

    private static Authorizer role(String role) {
        return new RoleAuthorizer(() -> new UserIdentity("subject", Set.of(role)));
    }

    private static MockMvc controller(DecisionRecordStore store, Authorizer authorizer, String scope) {
        return MockMvcBuilders.standaloneSetup(new DecisionRecordController(store, authorizer, scope))
                .setControllerAdvice(new ApiExceptionHandler(), new DecisionRecordExceptionAdvice()).build();
    }

    private void create(String system, String id) {
        store.create(system, id, "private input", "private assumptions", "private run");
    }

    private JsonNode page(String... pairs) throws Exception {
        var request = get(INDEX);
        for (int i = 0; i < pairs.length; i += 2) request.param(pairs[i], pairs[i + 1]);
        return JSON.readTree(mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
    }

    @Test
    void keepsExistingSingleSegmentIdsAndListsEmptyAndEvidenceOnlyRecords() throws Exception {
        assertThat(page()).isEqualTo(JSON.readTree("{\"items\":[],\"hasMore\":false}"));
        for (var id : List.of("index", "entries")) {
            create("S", id);
            mvc.perform(get(BASE + "/" + id)).andExpect(status().isOk()).andExpect(jsonPath("$.id").value(id));
        }
        mvc.perform(post(BASE + "/index/events").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"key\":\"k\",\"kind\":\"evidence\",\"payload\":{\"content\":\"private evidence\"}}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.appended").value(true));
        mvc.perform(get(BASE)).andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
        assertThat(page()).isEqualTo(JSON.readTree("""
                {"items":[
                  {"id":"entries","eventCount":0,"reportCount":0,"adoptionCount":0,"actualCount":0,
                   "correctionCount":0,"evidenceCount":0},
                  {"id":"index","eventCount":1,"reportCount":0,"adoptionCount":0,"actualCount":0,
                   "correctionCount":0,"evidenceCount":1}
                ],"hasMore":false}
                """));
    }

    @Test
    void evidenceFilterIsExactScopedAndDoesNotReduceAnyCounts() throws Exception {
        for (var id : List.of("a", "b", "c", "d")) create("S", id);
        create("T", "a");
        create("T", "other");
        var match = new RecordEvent(" Key ", null, new Evidence(null, "private"));
        store.append("T", "a", match);
        store.append("T", "other", match);
        store.append("S", "a", new RecordEvent(" Key ", null, new Adoption("direct", null)));
        store.append("S", "b", new RecordEvent("report", null, new CalculationReport("r", "v", new Original("raw"),
                List.of(new Candidate("A", "p1", true), new Candidate("B", "p2", false)))));
        store.append("S", "b", new RecordEvent("first", null, new Adoption("direct", null)));
        store.append("S", "b", new RecordEvent("second", null, new Adoption("new", null, "first")));
        store.append("S", "b", new RecordEvent("seen", null, new Actual("first", "a1")));
        store.append("S", "b", new RecordEvent("fix", null, new Correction("seen", "a2")));
        store.append("S", "b", new RecordEvent("other", null, new Evidence("fix", "other")));
        store.append("S", "b", match);
        store.append("S", "b", match);
        store.append("S", "c", new RecordEvent(" key ", null, new Evidence(null, "different")));
        store.append("S", "d", match);

        assertThat(page("limit", "1", "evidenceKey", " Key ")).isEqualTo(JSON.readTree("""
                {"items":[{"id":"b","eventCount":7,"reportCount":1,"adoptionCount":2,"actualCount":1,
                           "correctionCount":1,"evidenceCount":2}],"hasMore":true}
                """));
        var last = page("limit", "1", "after", "b", "evidenceKey", " Key ");
        assertThat(last.at("/items/0/id").asText()).isEqualTo("d");
        assertThat(last.required("hasMore").booleanValue()).isFalse();
        assertThat(page("evidenceKey", "Key").required("items").isEmpty()).isTrue();
        assertThat(page().required("items").size()).isEqualTo(4);
        assertThat(page().at("/items/0/evidenceCount").intValue()).isZero();
    }

    @Test
    void usesExclusiveRawIdsAndUtf8ByteOrderRatherThanUtf16Order() throws Exception {
        for (String id : List.of("🧪", "\uE000", "a", "A", " A ", " A")) create("S", id);
        var first = page("limit", "2");
        assertThat(first.at("/items/0/id").textValue()).isEqualTo(" A");
        assertThat(first.at("/items/1/id").textValue()).isEqualTo(" A ");
        assertThat(page("after", " A ").at("/items/0/id").textValue()).isEqualTo("A");
        assertThat(page("after", "B").at("/items/0/id").textValue()).isEqualTo("a");
        var end = page("after", "a", "limit", "2");
        assertThat(end.at("/items/0/id").textValue()).isEqualTo("\uE000");
        assertThat(end.at("/items/1/id").textValue()).isEqualTo("🧪");
        assertThat(end.required("hasMore").booleanValue()).isFalse();
    }

    @Test
    void defaultMaximumAndExactLastPageUseOneExtraIdForHasMore() throws Exception {
        for (int i = 100; i >= 0; --i) create("S", String.format(Locale.ROOT, "r%03d", i));
        var defaults = page();
        assertThat(defaults.required("items").size()).isEqualTo(20);
        assertThat(defaults.at("/items/19/id").textValue()).isEqualTo("r019");
        assertThat(defaults.required("hasMore").booleanValue()).isTrue();
        var full = page("limit", "100");
        assertThat(full.required("items").size()).isEqualTo(100);
        assertThat(full.required("hasMore").booleanValue()).isTrue();
        var last = page("limit", "1", "after", full.at("/items/99/id").textValue());
        assertThat(last.at("/items/0/id").textValue()).isEqualTo("r100");
        assertThat(last.required("hasMore").booleanValue()).isFalse();
        assertThat(page("after", "r100")).isEqualTo(JSON.readTree("{\"items\":[],\"hasMore\":false}"));
    }

    @Test
    void rejectsBodiesUnknownOrRepeatedParametersAndNoncanonicalValuesBeforeStorage() throws Exception {
        var records = mock(DecisionRecordStore.class);
        var client = controller(records, role("ROLE_PLATFORM_USER"), "S");
        for (String limit : List.of("", "0", "01", "001", "+1", "-1", " 1", "1 ", "1.0", "1e1",
                "１", "101", "9999999999999999999999")) {
            client.perform(get(INDEX).param("limit", limit)).andExpect(status().isBadRequest());
        }
        for (String key : List.of("after", "limit", "evidenceKey")) {
            client.perform(get(INDEX).param(key, "1", "1")).andExpect(status().isBadRequest());
            client.perform(get(INDEX).param(key, " ")).andExpect(status().isBadRequest());
            client.perform(get(INDEX).param(key, "")).andExpect(status().isBadRequest());
        }
        for (String key : List.of("businessSystemId", "candidateId", "input", "unknown")) {
            client.perform(get(INDEX).param(key, "x")).andExpect(status().isBadRequest());
        }
        client.perform(get(INDEX).contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isBadRequest());
        client.perform(get(INDEX).header("Transfer-Encoding", "chunked")).andExpect(status().isBadRequest());
        client.perform(context -> {
            var request = new MockHttpServletRequest(context, "GET", INDEX) {
                @Override public long getContentLengthLong() { return -1; }
            };
            request.setContent(new byte[]{1});
            request.removeHeader("Content-Length");
            return request;
        }).andExpect(status().isBadRequest());
        verifyNoInteractions(records);
    }

    @Test
    void reusesListAuthorizationAndRejectsMissingScopeAndNonPlatformRoles() throws Exception {
        var auth = mock(Authorizer.class);
        controller(store, auth, "S").perform(get(INDEX)).andExpect(status().isOk());
        verify(auth).require("list", "decision-record", "collection");
        var records = mock(DecisionRecordStore.class);
        controller(records, role("ROLE_PLATFORM_USER"), " ").perform(get(INDEX)).andExpect(status().isForbidden());
        for (String role : List.of("ROLE_INVOKER", "ROLE_RUNTIME")) {
            controller(records, role(role), "S").perform(get(INDEX)).andExpect(status().isForbidden());
        }
        verifyNoInteractions(records);
    }
}
