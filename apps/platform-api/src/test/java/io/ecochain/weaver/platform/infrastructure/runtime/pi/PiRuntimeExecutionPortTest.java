package io.ecochain.weaver.platform.infrastructure.runtime.pi;

import io.ecochain.weaver.platform.application.runtime.RuntimeBindingAuthority;
import io.ecochain.weaver.platform.application.runtime.RuntimeCancellationRequest;
import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionPort;
import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionRequest;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PiRuntimeExecutionPortTest {
    private final UUID runtimeId = UUID.randomUUID();
    private final PiRuntimeExecutionPort.Provider provider = mock(PiRuntimeExecutionPort.Provider.class);

    @Test
    void claimsOnlyWhenBothAdmissionAndProviderReadinessAreTrue() {
        when(provider.ready()).thenReturn(true);

        assertThat(port(id -> id.equals(runtimeId)).claimsRuntime(runtimeId)).isTrue();
        assertThat(port(id -> false).claimsRuntime(runtimeId)).isFalse();

        when(provider.ready()).thenReturn(false);
        assertThat(port(id -> true).claimsRuntime(runtimeId)).isFalse();
    }

    @Test
    void treatsAdmissionOrReadinessVerifierFailuresAsNotRoutable() {
        when(provider.ready()).thenThrow(new IllegalStateException("host unavailable"));
        assertThat(port(runtimeId::equals).claimsRuntime(runtimeId)).isFalse();

        org.mockito.Mockito.clearInvocations(provider);
        assertThat(port(id -> {
            throw new IllegalStateException("admission unavailable");
        }).claimsRuntime(runtimeId)).isFalse();
        verify(provider, org.mockito.Mockito.never()).ready();
    }

    @Test
    void refusesDispatchAndCancellationBeforeAdmissionWithoutCallingProvider() {
        RuntimeExecutionRequest request = request();
        PiRuntimeExecutionPort executionPort = port(id -> false);

        assertThatThrownBy(() -> executionPort.dispatch(request))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("pi runtime provider is not admitted or ready");
        assertThatThrownBy(() -> executionPort.cancel(cancellation(request)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("pi runtime provider is not admitted or ready");
        verify(provider, never()).dispatch(request);
        verify(provider, never()).cancel(cancellation(request));
    }

    @Test
    void delegatesNeutralCommandsAfterAdmissionAndReadiness() {
        RuntimeExecutionRequest request = request();
        RuntimeCancellationRequest cancellation = cancellation(request);
        RuntimeExecutionPort.DispatchResult dispatch = new RuntimeExecutionPort.DispatchResult(
                "pi/accepted", RuntimeExecutionPort.DispatchDisposition.ACCEPTED);
        RuntimeExecutionPort.CancelResult cancel = new RuntimeExecutionPort.CancelResult(
                RuntimeExecutionPort.CancelDisposition.DELIVERED);
        when(provider.ready()).thenReturn(true);
        when(provider.dispatch(request)).thenReturn(dispatch);
        when(provider.cancel(cancellation)).thenReturn(cancel);
        PiRuntimeExecutionPort executionPort = port(runtimeId::equals);

        assertThat(executionPort.dispatch(request)).isSameAs(dispatch);
        assertThat(executionPort.cancel(cancellation)).isSameAs(cancel);
    }

    @Test
    void rejectsMissingProviderOutcomes() {
        RuntimeExecutionRequest request = request();
        when(provider.ready()).thenReturn(true);
        PiRuntimeExecutionPort executionPort = port(id -> true);

        assertThatThrownBy(() -> executionPort.dispatch(request))
                .hasMessage("pi runtime provider returned no dispatch outcome");
        assertThatThrownBy(() -> executionPort.cancel(cancellation(request)))
                .hasMessage("pi runtime provider returned no cancellation outcome");
    }

    private PiRuntimeExecutionPort port(PiRuntimeExecutionPort.Admission admission) {
        return new PiRuntimeExecutionPort(PiRuntimeExecutionPort.hostOwnedRegistration(admission, provider));
    }

    @Test
    void rejectsAPlainRegistrationEvenWhenItsAdmissionAndProviderAreReady() {
        when(provider.ready()).thenReturn(true);
        PiRuntimeExecutionPort.Registration plain = new PiRuntimeExecutionPort.Registration(id -> true, provider);

        assertThatThrownBy(() -> new PiRuntimeExecutionPort(plain))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("pi runtime registration must be created by the host-owned factory");
    }

    private RuntimeExecutionRequest request() {
        return new RuntimeExecutionRequest(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), runtimeId,
                "{}", "pi://host", "file:///artifact", "sha256:digest", "{}", "{}", 0, 1, null,
                RuntimeBindingAuthority.DURABLE_EXECUTION_PORT);
    }

    private static RuntimeCancellationRequest cancellation(RuntimeExecutionRequest request) {
        return new RuntimeCancellationRequest(request, Instant.parse("2026-09-29T00:00:00Z"), "operator");
    }
}
