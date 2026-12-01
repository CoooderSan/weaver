package io.ecochain.weaver.platform.interfaces.http;

import io.ecochain.weaver.platform.application.ControlPlaneService;
import io.ecochain.weaver.platform.application.invocation.DeploymentInvocationService;
import io.ecochain.weaver.platform.application.security.Authorizer;
import io.ecochain.weaver.platform.infrastructure.security.SecurityConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import java.util.List;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(value = DeploymentInvocationController.class,
        excludeAutoConfiguration = org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration.class)
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ContextConfiguration(classes = {DeploymentInvocationController.class, SecurityConfiguration.class})
@ActiveProfiles("invocation-deny-all-fixture")
class DeploymentInvocationSecurityTest {
    @Autowired MockMvc mvc;
    @MockitoBean DeploymentInvocationService invocations;
    @MockitoBean ControlPlaneService runs;
    @MockitoBean Authorizer authorizer;
    @MockitoBean InvocationRequestReader requests;
    @MockitoBean RunWaitService waits;

    @Test void nonLocalDenyAllIncludesEveryNewRouteBeforeLookupOrParsing() throws Exception {
        String binding = "/api/v1/deployments/00000000-0000-0000-0000-000000000001/invocation-key";
        for (String token : List.of("", "fixture-user", "fixture-runtime", "fixture-platform")) {
            for (var request : List.of(get(binding), put(binding).content("{\"invocationKey\":\"fixture\"}"),
                    post("/api/v1/deployments/by-key/fixture/runs").content("{\"input\":{}}"))) {
                if (!token.isEmpty()) request.header("Authorization", "Bearer " + token);
                mvc.perform(request.contentType("application/json")).andExpect(status().isForbidden());
            }
        }
        verifyNoInteractions(invocations, runs, authorizer, requests, waits);
    }
}
