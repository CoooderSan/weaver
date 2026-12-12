package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.application.invocation.InvokerService;
import io.ecochain.weaver.platform.application.publication.AgentAdmissionException;
import io.ecochain.weaver.platform.application.publication.AgentHostGateway;
import io.ecochain.weaver.platform.infrastructure.security.SecurityConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Real MVC/security filters with mocked gateway: not browser or database integration. */
@WebMvcTest(value = AgentCatalogController.class,
        excludeAutoConfiguration = org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration.class)
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ContextConfiguration(classes = {AgentCatalogController.class, ApiExceptionHandler.class, SecurityConfiguration.class})
@Import(SecurityConfiguration.class)
@ActiveProfiles("local")
@TestPropertySource(properties = {"weaver.platform.local.user-token=fixture-user", "weaver.platform.local.runtime-token=fixture-runtime"})
class AgentCatalogControllerTest {
    @Autowired MockMvc mvc;
    @MockitoBean AgentHostGateway gateway;
    /** local 安全链现在依赖调用方过滤器，切片测试需提供 InvokerService */
    @MockitoBean InvokerService invokers;
    private final UUID runtime = UUID.fromString("00000000-0000-0000-0000-000000000001");

    @Test void userCanReadButAnonymousAndWorkloadCredentialsCannot() throws Exception {
        when(gateway.catalog(runtime)).thenReturn(new ObjectMapper().createObjectNode().put("catalogDigest", "fixture-projection"));
        String path = "/api/v1/runtimes/" + runtime + "/agent-catalog";
        mvc.perform(get(path).header("Authorization", "Bearer fixture-user"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.catalogDigest").value("fixture-projection"));
        for (String credential : new String[] {"fixture-platform", "fixture-runtime", ""})
            mvc.perform(get(path).header("Authorization", "Bearer " + credential).header("X-Weaver-Runtime-Id", runtime.toString()))
                    .andExpect(status().isForbidden());
        verify(gateway, times(1)).catalog(runtime);
    }

    @Test void invalidIdentityNeverReachesHostAndUnavailableIsNotAnEmptyCatalog() throws Exception {
        mvc.perform(get("/api/v1/runtimes/not-a-uuid/agent-catalog").header("Authorization", "Bearer fixture-user"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(gateway);
        when(gateway.catalog(runtime)).thenThrow(new AgentAdmissionException(AgentAdmissionException.Kind.UNAVAILABLE, false));
        mvc.perform(get("/api/v1/runtimes/" + runtime + "/agent-catalog").header("Authorization", "Bearer fixture-user"))
                .andExpect(status().isServiceUnavailable()).andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.status").value(503)).andExpect(jsonPath("$.detail").value("Agent Host catalog unavailable"));
        doThrow(new AgentAdmissionException(AgentAdmissionException.Kind.NOT_APPROVED, false)).when(gateway).catalog(runtime);
        mvc.perform(get("/api/v1/runtimes/" + runtime + "/agent-catalog").header("Authorization", "Bearer fixture-user"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.status").value(404));
    }
}
