package io.ecochain.weaver.platform.interfaces.http;

import io.ecochain.weaver.platform.application.invocation.InvokerService;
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
import java.util.UUID;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(value = InvokerController.class,
        excludeAutoConfiguration = org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration.class)
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ContextConfiguration(classes = {InvokerController.class, SecurityConfiguration.class})
@ActiveProfiles("invocation-deny-all-fixture")
class InvokerSecurityTest {
    @Autowired MockMvc mvc;
    @MockitoBean InvokerService invokers;

    @Test
    void productionDenyAllKeepsInvokerRoutesClosed() throws Exception {
        UUID id = UUID.fromString("00000000-0000-0000-0000-000000000001");
        for (String token : List.of("", "fixture-user", "fixture-runtime", "fixture-platform", "wvk_dead")) {
            for (var request : List.of(
                    post("/api/v1/invokers").content("{\"subject\":\"x\"}"),
                    get("/api/v1/invokers"),
                    post("/api/v1/invokers/" + id + "/credentials"),
                    post("/api/v1/invokers/" + id + "/credentials/rotate"),
                    put("/api/v1/invokers/" + id).content("{\"subject\":\"renamed\"}"),
                    put("/api/v1/invokers/" + id + "/deployments/" + id),
                    delete("/api/v1/invokers/" + id + "/deployments/" + id),
                    get("/api/v1/invokers/" + id),
                    get("/api/v1/invokers/" + id + "/runs"),
                    post("/api/v1/invocations/by-id/" + id + "/runs").content("{\"input\":{}}"))) {
                if (!token.isEmpty()) {
                    request.header("Authorization", "Bearer " + token);
                }
                mvc.perform(request.contentType("application/json")).andExpect(status().isForbidden());
            }
        }
        verifyNoInteractions(invokers);
    }
}
