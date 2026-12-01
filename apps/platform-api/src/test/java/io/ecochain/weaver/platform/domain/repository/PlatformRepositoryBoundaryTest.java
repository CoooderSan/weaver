package io.ecochain.weaver.platform.domain.repository;

import static org.assertj.core.api.Assertions.assertThat;

import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryStatePort;
import java.lang.reflect.RecordComponent;
import org.junit.jupiter.api.Test;

class PlatformRepositoryBoundaryTest {
    @Test
    void recoveryStatePortIsASeparateBoundedReadContract() {
        assertThat(RuntimeRecoveryStatePort.class.isAssignableFrom(PlatformRepository.class)).isFalse();
        assertThat(PlatformRepository.class.getDeclaredMethods())
                .extracting(java.lang.reflect.Method::getName)
                .doesNotContain("findRecoveryState");
        assertThat(RuntimeRecoveryStatePort.class.getDeclaredMethods())
                .extracting(java.lang.reflect.Method::getName)
                .containsExactly("findRecoveryState");
        assertThat(RuntimeRecoveryStatePort.RecoveryState.class.getRecordComponents())
                .extracting(RecordComponent::getName)
                .containsExactly("runId", "runtimeId", "executionId", "status");
    }
}
