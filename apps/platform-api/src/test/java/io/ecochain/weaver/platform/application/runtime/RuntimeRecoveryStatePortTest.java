package io.ecochain.weaver.platform.application.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.ecochain.weaver.platform.domain.model.RunStatus;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class RuntimeRecoveryStatePortTest {
    private static final UUID RUN_ID = UUID.randomUUID();
    private static final UUID RUNTIME_ID = UUID.randomUUID();

    @Test
    void recoveryStateRequiresRunRuntimeAndStatus() {
        assertThatThrownBy(() -> state(null, RUNTIME_ID, null, RunStatus.DISPATCHING))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("runId");
        assertThatThrownBy(() -> state(RUN_ID, null, null, RunStatus.DISPATCHING))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("runtimeId");
        assertThatThrownBy(() -> state(RUN_ID, RUNTIME_ID, null, null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("status");
    }

    @Test
    void recoveryStateRejectsUnboundedOrNonPrintableExecutionIdentity() {
        assertThatThrownBy(() -> state(RUN_ID, RUNTIME_ID, " ", RunStatus.RUNNING))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("bounded printable");
        assertThatThrownBy(() -> state(RUN_ID, RUNTIME_ID, "execution\nidentity", RunStatus.RUNNING))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("bounded printable");
        assertThatThrownBy(() -> state(RUN_ID, RUNTIME_ID, "x".repeat(256), RunStatus.RUNNING))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("bounded printable");
    }

    @Test
    void recoveryStateAcceptsAbsentOrBoundedExecutionIdentity() {
        assertThatCode(() -> state(RUN_ID, RUNTIME_ID, null, RunStatus.DISPATCHING))
                .doesNotThrowAnyException();

        var recovered = state(RUN_ID, RUNTIME_ID, "opaque-execution", RunStatus.RUNNING);
        assertThat(recovered.executionId()).isEqualTo("opaque-execution");
    }

    private static RuntimeRecoveryStatePort.RecoveryState state(
            UUID runId, UUID runtimeId, String executionId, RunStatus status) {
        return new RuntimeRecoveryStatePort.RecoveryState(runId, runtimeId, executionId, status);
    }
}
