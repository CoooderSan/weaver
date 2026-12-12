package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 测试里开通调用方、签发凭证并绑定 Deployment。secret 只从签发响应读取。
 */
final class InvokerHttpSupport {
    private InvokerHttpSupport() {
    }

    /**
     * @param mvc          MockMvc
     * @param json         JSON
     * @param userToken    本地 user bearer
     * @param deploymentId 要绑定的 Deployment
     * @param subject      调用方主体
     * @return 签发结果（含一次性 secret）
     */
    static Issued issueAndBind(MockMvc mvc, ObjectMapper json, String userToken, UUID deploymentId, String subject)
            throws Exception {
        JsonNode created = json.readTree(mvc.perform(post("/api/v1/invokers")
                        .header("Authorization", "Bearer " + userToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subject\":\"" + subject + "\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        UUID invokerId = UUID.fromString(created.path("id").asText());
        JsonNode issued = json.readTree(mvc.perform(post("/api/v1/invokers/" + invokerId + "/credentials")
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        mvc.perform(put("/api/v1/invokers/" + invokerId + "/deployments/" + deploymentId)
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isCreated());
        String secret = issued.path("secret").asText();
        if (!secret.startsWith("wvk_")) {
            throw new IllegalStateException("issued secret missing wvk_ prefix");
        }
        return new Issued(invokerId, created.path("subject").asText(), secret);
    }

    record Issued(UUID invokerId, String subject, String secret) {
    }
}
