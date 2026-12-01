package io.ecochain.weaver.platform.infrastructure.runtime.pi;

import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryPort;

import java.time.Instant;
import java.util.UUID;

/**
 * Provider-neutral durable mutation seam for Pi recovery evidence.
 *
 * <p>Implementations must perform identity checks and the Run mutation in one
 * transaction.  The seam intentionally carries the terminal signal rather
 * than a provider journal row, so it cannot accidentally depend on a vendor-specific
 * execution journal or opaque vendor UUID parsing.</p>
 */
public interface PiRuntimeRecoveryMutation {
    boolean recordRecoveryEvidence(RuntimeRecoveryPort.RecoveryResult recovery, Instant projectedAt);

    boolean bindRecoveredExecution(UUID runId, UUID runtimeId, String executionId, Instant observedAt);

    boolean settleRecoveredExecution(UUID runId, UUID runtimeId, String executionId,
                                     RuntimeRecoveryPort.TerminalSignal terminalSignal,
                                     Instant completedAt, Instant observedAt);
}
