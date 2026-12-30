package io.ecochain.weaver.platform.application.runtime;

import java.time.Duration;
import java.time.Instant;

public interface RuntimeRunGateway {
    Accepted submit(RuntimeExecutionRequest dispatch, Duration timeout);

    void cancel(RuntimeExecutionRequest dispatch, Instant requestedAt, String reason, Duration timeout);

    record Accepted(String executionId) {
        private static final int MAX_EXECUTION_ID_LENGTH = 255;

        public Accepted {
            if (executionId == null || executionId.isBlank()
                    || executionId.length() > MAX_EXECUTION_ID_LENGTH
                    || executionId.codePoints().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("execution identity is not a bounded printable value");
            }
        }
    }

    /** A run-bound acknowledgement that the Host is temporarily unavailable before acceptance. */
    final class SubmitNotAcceptedException extends RuntimeException {
        public SubmitNotAcceptedException() { super("Runtime unavailable before acceptance (HTTP 503)"); }
    }

    /** Definite rejection of this submission, not evidence about earlier ambiguous attempts. */
    final class SubmitRejectedException extends RuntimeException {
        public SubmitRejectedException() { super("Runtime rejected submit before acceptance (HTTP 422)"); }
    }
}
