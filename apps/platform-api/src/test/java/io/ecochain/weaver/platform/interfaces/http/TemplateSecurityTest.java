package io.ecochain.weaver.platform.interfaces.http;

import io.ecochain.weaver.platform.application.template.TemplateService;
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

@WebMvcTest(value=TemplateController.class,excludeAutoConfiguration=org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration.class)
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@ContextConfiguration(classes={TemplateController.class,SecurityConfiguration.class})
@ActiveProfiles("template-deny-all-fixture")
class TemplateSecurityTest {
    @Autowired MockMvc mvc;
    @MockitoBean TemplateService templates;
    @Test void nonLocalDeniesEveryTemplateRouteBeforeParsingOrLookup() throws Exception {
        String base="/api/v1/agent-templates", item=base+"/00000000-0000-0000-0000-000000000001";
        for(String token:List.of("","fixture-user","fixture-runtime","fixture-platform")) {
            for(var request:List.of(get(base),post(base),get(item),put(item+"/draft"),get(item+"/versions"),
                    get(item+"/versions/00000000-0000-0000-0000-000000000002"),post(item+"/publications"))) {
                if(!token.isEmpty()) request.header("Authorization","Bearer "+token);
                mvc.perform(request.contentType("application/json").content("malformed")).andExpect(status().isForbidden());
            }
        }
        verifyNoInteractions(templates);
    }
}
