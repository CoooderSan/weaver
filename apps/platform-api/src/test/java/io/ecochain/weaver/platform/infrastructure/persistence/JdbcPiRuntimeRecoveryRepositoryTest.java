package io.ecochain.weaver.platform.infrastructure.persistence;

import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryPort;
import io.ecochain.weaver.platform.infrastructure.persistence.repository.JdbcPiRuntimeRecoveryRepository;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

class JdbcPiRuntimeRecoveryRepositoryTest {
    @Test
    void rejectsUnboundedOrControlCharacterExecutionIdentityBeforeDatabaseAccess() {
        var repository = new JdbcPiRuntimeRecoveryRepository(mock(JdbcTemplate.class));
        UUID run = UUID.randomUUID();
        UUID runtime = UUID.randomUUID();
        Instant now = Instant.parse("2026-09-29T00:00:00Z");
        assertThatThrownBy(() -> repository.bindRecoveredExecution(run, runtime, "bad\nidentity", now))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("invalid-runtime-recovery-identity");
        assertThatThrownBy(() -> repository.bindRecoveredExecution(run, runtime, "x".repeat(256), now))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("invalid-runtime-recovery-identity");
        org.assertj.core.api.Assertions.assertThat(repository.settleRecoveredExecution(run, runtime, "pi-1",
                RuntimeRecoveryPort.TerminalSignal.NONE, now, now)).isFalse();
    }

    @Test
    void persistsProviderVersionSoRestartedRecoveryCannotAcceptAnOlderObservation() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
        when(jdbc.query(anyString(),
                org.mockito.ArgumentMatchers.<ResultSetExtractor<JdbcPiRuntimeRecoveryRepository.CapabilityLock>>any(),
                any(), any()))
                .thenReturn(new JdbcPiRuntimeRecoveryRepository.CapabilityLock(1L, 0L, 1L));
        var repository = new JdbcPiRuntimeRecoveryRepository(jdbc);
        UUID run = UUID.randomUUID();
        UUID runtime = UUID.randomUUID();
        Instant observed = Instant.parse("2026-09-29T00:00:00Z");
        var recovery = new RuntimeRecoveryPort.RecoveryResult(run, runtime, "pi-1", true,
                RuntimeRecoveryPort.TerminalSignal.NONE, observed,
                "sha256:" + "a".repeat(64), "may-have-run", 12L, 7L);

        org.assertj.core.api.Assertions.assertThat(repository.recordRecoveryEvidence(recovery, observed)).isTrue();
        org.mockito.ArgumentCaptor<Object[]> args = org.mockito.ArgumentCaptor.forClass(Object[].class);
        org.mockito.Mockito.verify(jdbc).update(anyString(), args.capture());
        Object[] values = args.getValue();
        // provider_state_version is immediately after observed_cursor and before the local fence version.
        org.assertj.core.api.Assertions.assertThat(values).contains(12L, 7L, 0L);
    }
}
