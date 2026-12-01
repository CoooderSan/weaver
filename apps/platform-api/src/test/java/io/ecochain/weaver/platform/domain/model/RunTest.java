package io.ecochain.weaver.platform.domain.model;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RunTest {
    private static final Instant NOW = Instant.parse("2026-09-04T00:00:00Z");

    @Test
    void followsTheDeclaredLifecycle() {
        Run run = newRun();

        run.transitionTo(RunStatus.DISPATCHING, NOW.plusSeconds(1));
        run.bindSession("session-1", NOW.plusSeconds(2));
        run.transitionTo(RunStatus.RUNNING, NOW.plusSeconds(3));
        run.transitionTo(RunStatus.SUCCEEDED, NOW.plusSeconds(4));

        assertThat(run.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(run.sessionId()).isEqualTo("session-1");
        assertThat(run.stateVersion()).isEqualTo(4);
    }

    @Test
    void rejectsTerminalStateRegression() {
        Run run = newRun();
        run.transitionTo(RunStatus.CANCELLED, NOW.plusSeconds(1));

        assertThatThrownBy(() -> run.transitionTo(RunStatus.RUNNING, NOW.plusSeconds(2)))
                .isInstanceOf(InvalidRunTransitionException.class);
    }

    @Test
    void sessionBindingIsIdempotentButCannotBeReassigned() {
        Run run = newRun();
        run.bindSession("session-1", NOW);
        run.bindSession("session-1", NOW.plusSeconds(1));

        assertThat(run.stateVersion()).isOne();
        assertThatThrownBy(() -> run.bindSession("session-2", NOW.plusSeconds(2)))
                .isInstanceOf(IllegalStateException.class);
    }

    private Run newRun() {
        return new Run(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), "{}", NOW);
    }
}
