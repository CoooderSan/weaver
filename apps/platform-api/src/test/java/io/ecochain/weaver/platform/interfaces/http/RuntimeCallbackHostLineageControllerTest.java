package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.application.ControlPlaneService;
import io.ecochain.weaver.platform.application.pool.RuntimeHostAdmissionReceiptService;
import io.ecochain.weaver.platform.application.pool.RuntimeHostLineageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Runtime callback 上 host-lineage / 准入回执读写端点
 */
class RuntimeCallbackHostLineageControllerTest {
    private static final UUID RUNTIME = UUID.fromString("12121212-1212-4121-8121-121212121212");
    private static final UUID LINEAGE = UUID.fromString("34343434-3434-4343-8343-343434343434");
    private static final UUID REVISION = UUID.fromString("56565656-5656-4565-8565-565656565656");

    private RuntimeHostLineageService hostLineages;
    private RuntimeHostAdmissionReceiptService admissionReceipts;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        hostLineages = mock(RuntimeHostLineageService.class);
        admissionReceipts = mock(RuntimeHostAdmissionReceiptService.class);
        mvc = MockMvcBuilders.standaloneSetup(new RuntimeCallbackController(
                mock(ControlPlaneService.class),
                new ObjectMapper(),
                mock(RuntimeCallbackRequestReader.class),
                hostLineages,
                admissionReceipts)).build();
    }

    @Test
    void getHostLineageReturns404WhenMissing() throws Exception {
        when(hostLineages.find(RUNTIME)).thenReturn(Optional.empty());

        mvc.perform(get("/internal/v1/runtimes/{runtimeId}/host-lineage", RUNTIME))
                .andExpect(status().isNotFound());
    }

    @Test
    void getAndRegisterHostLineageReturnCanonicalId() throws Exception {
        when(hostLineages.find(RUNTIME)).thenReturn(Optional.of(LINEAGE));
        when(hostLineages.registerOrResolve(RUNTIME, LINEAGE)).thenReturn(LINEAGE);

        mvc.perform(get("/internal/v1/runtimes/{runtimeId}/host-lineage", RUNTIME))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hostStateLineageId").value(LINEAGE.toString()));

        mvc.perform(post("/internal/v1/runtimes/{runtimeId}/host-lineage", RUNTIME)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"hostStateLineageId\":\"" + LINEAGE + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hostStateLineageId").value(LINEAGE.toString()));
    }

    @Test
    void getAdmissionReceiptReturns404WhenMissing() throws Exception {
        when(admissionReceipts.find(RUNTIME, REVISION)).thenReturn(Optional.empty());

        mvc.perform(get("/internal/v1/runtimes/{runtimeId}/admission-receipts/{revisionId}", RUNTIME, REVISION))
                .andExpect(status().isNotFound());
    }

    @Test
    void getAndRegisterAdmissionReceiptReturnCanonicalJson() throws Exception {
        Instant admittedAt = Instant.parse("2026-11-03T00:00:00Z");
        String receipt = "{\"deploymentRevisionId\":\"" + REVISION + "\",\"admittedAt\":\"" + admittedAt + "\"}";
        when(admissionReceipts.find(RUNTIME, REVISION)).thenReturn(Optional.of(receipt));
        when(admissionReceipts.registerOrResolve(RUNTIME, REVISION, receipt, admittedAt)).thenReturn(receipt);

        mvc.perform(get("/internal/v1/runtimes/{runtimeId}/admission-receipts/{revisionId}", RUNTIME, REVISION))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.receiptCanonical").value(receipt));

        mvc.perform(post("/internal/v1/runtimes/{runtimeId}/admission-receipts/{revisionId}", RUNTIME, REVISION)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"receiptCanonical\":" + new ObjectMapper().writeValueAsString(receipt)
                                + ",\"admittedAt\":\"" + admittedAt + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.receiptCanonical").value(receipt));
    }
}
