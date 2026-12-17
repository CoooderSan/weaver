package io.ecochain.weaver.platform.application.invocation;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RunCallerEvidenceTest {
    /**
     * 工厂序列化不得包含凭据形字段，且 by-key/by-id 约束成立
     */
    @Test
    void serializesNonSecretIdentityAndRejectsInvalidEntry() {
        UUID deploymentId = UUID.randomUUID();
        InvocationKeyBindings bindings = mock(InvocationKeyBindings.class);
        when(bindings.findKey(deploymentId)).thenReturn("report-test");
        RunCallerEvidenceFactory factory = new RunCallerEvidenceFactory(bindings, new ObjectMapper());

        String byId = factory.toJson(factory.forById(deploymentId, "local-user"));
        assertThat(byId).contains("\"entry\":\"by-id\"", "\"invocationKey\":\"report-test\"", "local-user",
                "\"invokerId\":null", "\"invokerSubject\":null");
        assertThat(byId).doesNotContain("Bearer", "token", "password", "secret", "wvk_");

        Invoker invoker = new Invoker(UUID.fromString("00000000-0000-4000-8000-0000000000bb"), "billing-bot",
                java.time.Instant.parse("2026-09-05T00:00:00Z"), java.util.List.of(deploymentId), "a1f3", false, false);
        String withInvoker = factory.toJson(factory.forById(deploymentId, "local-user", invoker),
                InvocationAuthDecision.allow(invoker));
        assertThat(withInvoker).contains("\"invokerSubject\":\"billing-bot\"", invoker.id().toString(),
                "\"decision\":\"allow\"");
        assertThat(withInvoker).doesNotContain("wvk_", "Bearer", "secret", "a1f3");

        String byKey = factory.toJson(factory.forByKey(deploymentId, "report-test", "local-user"));
        assertThat(byKey).contains("\"entry\":\"by-key\"");

        assertThatThrownBy(() -> new RunCallerEvidence(deploymentId, null, "user", "by-key", null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RunCallerEvidence.byId(deploymentId, "ABC", "user"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
