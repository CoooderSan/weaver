package io.ecochain.weaver.platform.application.runtime;

import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.UUID;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OperatorSettlementTest {
    private static final String DIGEST = "sha256:" + "a".repeat(64);

    @Test void requestRejectsUnboundedAndInvalidValues() {
        UUID run = UUID.randomUUID();
        UUID runtime = UUID.randomUUID();
        assertThatThrownBy(() -> request("", run, runtime)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OperatorSettlement.Request("k", run, runtime, 0, "actor", "reason", DIGEST,
                OperatorSettlement.Decision.RELEASED, Instant.now())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OperatorSettlement.Request("k", run, runtime, 1, "actor\n", "reason", DIGEST,
                OperatorSettlement.Decision.RELEASED, Instant.now())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OperatorSettlement.Request("k", run, runtime, 1, "actor", "reason", "bad",
                OperatorSettlement.Decision.SETTLED, Instant.now())).isInstanceOf(IllegalArgumentException.class);
    }

    private static OperatorSettlement.Request request(String key, UUID run, UUID runtime) {
        return new OperatorSettlement.Request(key, run, runtime, 1, "operator", "uncertain dispatch", DIGEST,
                OperatorSettlement.Decision.RELEASED, Instant.now());
    }
}
