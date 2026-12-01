package io.ecochain.weaver.platform.infrastructure.runtime.pi;

import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryPort;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Recovery adapter for a host-owned Pi runtime.
 *
 * <p>This adapter is intentionally provider-neutral at the control-plane
 * boundary. The injected transport can query the Pi host, but cannot launch,
 * prompt, or retry an execution. Unknown transport facts fail closed and are
 * left for the shared recovery worker to retry on a later observation pass.</p>
 */
public final class PiRuntimeRecoveryProvider implements RuntimeRecoveryPort {
    private static final int MAX_BATCH_SIZE = 1_024;
    private final UUID runtimeId;
    private final PiRuntimeRecoveryTransport transport;

    public PiRuntimeRecoveryProvider(UUID runtimeId, PiRuntimeRecoveryTransport transport) {
        this.runtimeId = Objects.requireNonNull(runtimeId, "runtimeId");
        this.transport = Objects.requireNonNull(transport, "transport");
    }

    @Override
    public List<UUID> recoveryCandidates(int limit) {
        if (limit < 1 || limit > MAX_BATCH_SIZE) {
            throw new IllegalArgumentException("invalid-pi-recovery-limit");
        }
        List<UUID> candidates = transport.recoveryCandidates(limit);
        if (candidates == null) throw new IllegalStateException("pi recovery candidate scan returned null");
        if (candidates.size() > limit) throw new IllegalStateException("pi recovery candidate batch exceeds limit");
        HashSet<UUID> unique = new HashSet<>();
        for (UUID candidate : candidates) {
            if (candidate == null || !unique.add(candidate)) {
                throw new IllegalStateException("pi recovery candidate batch is malformed");
            }
        }
        return List.copyOf(candidates);
    }

    @Override
    public RuntimeRecoveryPort.RecoveryResult recover(UUID runId) {
        Objects.requireNonNull(runId, "runId");
        RuntimeRecoveryPort.RecoveryResult result = transport.reconcile(runId);
        if (result == null) throw new IllegalStateException("pi recovery returned null result");
        if (!runId.equals(result.runId())) {
            throw new IllegalStateException("pi recovery returned a different Run identity");
        }
        if (!runtimeId.equals(result.runtimeId())) {
            throw new IllegalStateException("pi recovery returned a different Runtime identity");
        }
        // Constructing RecoveryResult already rejects impossible combinations
        // such as terminal evidence without accepted execution evidence. Keep
        // this explicit guard close to the transport boundary for readability.
        if (!result.executionAccepted() && result.terminalSignal() != RuntimeRecoveryPort.TerminalSignal.NONE) {
            throw new IllegalStateException("pi recovery terminal evidence is not accepted");
        }
        return result;
    }
}
