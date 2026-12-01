package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.ecochain.weaver.platform.application.lockfile.LockfileApi;
import io.ecochain.weaver.platform.application.lockfile.LockfileFixtures;
import io.ecochain.weaver.platform.application.lockfile.LockfileService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.List;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP 契约：B1 拒绝 lockVersion 回传、exact pin、B2 null lockVersion；安全分层由集成测试覆盖
 */
class LockfileControllerTest {
    private static final String DIGEST = "sha256:" + "a".repeat(64);

    private LockfileService lockfiles;
    private MockMvc mvc;
    private ObjectMapper json;

    @BeforeEach
    void setUp() {
        lockfiles = mock(LockfileService.class);
        json = JsonMapper.builder()
                .addModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .build();
        LockfileRequestReader reader = new LockfileRequestReader();
        mvc = MockMvcBuilders.standaloneSetup(
                        new LockContributionController(lockfiles, reader),
                        new LockfileController(lockfiles, reader))
                .setControllerAdvice(new LockfileExceptionAdvice(), new ApiExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(json))
                .build();
    }

    @Test
    void contributionParsesLockAndRejectsRangePin() throws Exception {
        when(lockfiles.register(any())).thenReturn(new LockfileApi.ContributionResponse(
                "platform", "weaver-root", "v1", DIGEST, DIGEST, true, true));
        mvc.perform(post("/api/v1/lockfiles/contributions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(contribution("v1", LockfileFixtures.singlePackage("foo", "1.0.0", "sha512-a"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.stateDigest").value(DIGEST));
        mvc.perform(post("/api/v1/lockfiles/contributions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(contribution("v2", LockfileFixtures.ranged("^1.0.0"))))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().string(containsString("lock-pin-required")));
        verify(lockfiles, times(1)).register(any());
    }

    @Test
    void latestExposesB2NullLockVersionAndBuildsRejectClientAssignedVersion() throws Exception {
        when(lockfiles.latest()).thenReturn(new LockfileApi.LatestResponse(
                DIGEST, "lockfileVersion: '9.0'\n", "pending", null, 3L, 1, "BUILD_FAILED"));
        when(lockfiles.reportBuild(any())).thenReturn(new LockfileApi.BuildResponse(12L, DIGEST, "ready"));
        when(lockfiles.events(0)).thenReturn(new LockfileApi.EventListResponse(List.of(
                new LockfileApi.EventResponse(1L, "lock.changed", DIGEST, null, null, Instant.parse("2026-11-09T12:00:00Z")))));
        when(lockfiles.version(12)).thenReturn(new LockfileApi.VersionResponse(
                12L, DIGEST, "content", LockfileFixtures.imageRef('a'), Instant.parse("2026-11-09T12:00:00Z")));

        mvc.perform(get("/internal/v1/lockfiles/latest"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lockVersion").value(nullValue()))
                .andExpect(jsonPath("$.lastReadyLockVersion").value(3))
                .andExpect(jsonPath("$.status").value("pending"));
        mvc.perform(get("/internal/v1/lockfiles/12"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lockVersion").value(12));
        mvc.perform(get("/internal/v1/lockfiles/events?after=0"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].event").value("lock.changed"));
        ObjectNode illegal = json.createObjectNode()
                .put("stateDigest", DIGEST)
                .put("buildStatus", "ready")
                .put("imageRef", LockfileFixtures.imageRef('a'))
                .put("lockVersion", 99);
        mvc.perform(post("/internal/v1/lockfiles/builds")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(illegal.toString()))
                .andExpect(status().isBadRequest())
                .andExpect(content().string(containsString("lock-invalid-request")));
        verify(lockfiles, never()).reportBuild(any());
        mvc.perform(post("/internal/v1/lockfiles/builds")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.createObjectNode()
                                .put("stateDigest", DIGEST)
                                .put("buildStatus", "ready")
                                .put("imageRef", LockfileFixtures.imageRef('a'))
                                .toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lockVersion").value(12));
        mvc.perform(post("/internal/v1/lockfiles/rollback")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isNotFound());
    }

    private String contribution(String version, String yaml) throws Exception {
        ObjectNode body = json.createObjectNode();
        body.put("sourceKind", "platform");
        body.put("sourceId", "weaver-root");
        body.put("version", version);
        body.put("lockfile", yaml);
        return json.writeValueAsString(body);
    }
}
