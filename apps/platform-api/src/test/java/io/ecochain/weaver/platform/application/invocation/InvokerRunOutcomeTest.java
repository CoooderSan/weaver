package io.ecochain.weaver.platform.application.invocation;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class InvokerRunOutcomeTest {
    @Test
    void mapsAuthDenyAndSettledRunsWithoutCollapsingAnInFlightRun() {
        assertThat(InvokerRunOutcome.of("deny", "FAILED")).isEqualTo(InvokerRunOutcome.DENIED);
        assertThat(InvokerRunOutcome.of("deny", "succeeded")).isEqualTo(InvokerRunOutcome.DENIED);
        assertThat(InvokerRunOutcome.of("allow", "SUCCEEDED")).isEqualTo(InvokerRunOutcome.SUCCEEDED);
        assertThat(InvokerRunOutcome.of("allow", "failed")).isEqualTo(InvokerRunOutcome.FAILED);
        assertThat(InvokerRunOutcome.of("allow", "CANCELLED")).isEqualTo(InvokerRunOutcome.FAILED);
        assertThat(InvokerRunOutcome.of("allow", "RUNNING")).isEqualTo(InvokerRunOutcome.PENDING);
        assertThat(InvokerRunOutcome.of(null, "queued")).isEqualTo(InvokerRunOutcome.PENDING);
    }
}
