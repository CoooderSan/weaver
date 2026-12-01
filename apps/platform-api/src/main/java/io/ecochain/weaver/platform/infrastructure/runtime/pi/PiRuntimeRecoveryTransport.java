package io.ecochain.weaver.platform.infrastructure.runtime.pi;

import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryPort;

import java.util.List;
import java.util.UUID;

/**
 * Provider-neutral observation seam for an admitted Pi host.
 *
 * <p>The transport exposes only durable candidate discovery and read-only
 * reconciliation. It deliberately has no submit, prompt, retry, or model
 * operation, so recovering an uncertain execution cannot replay it blindly.</p>
 */
public interface PiRuntimeRecoveryTransport {
    /** Returns durable run identities whose Pi execution needs reconciliation. */
    List<UUID> recoveryCandidates(int limit);

    /** Reconciles one already-durable execution without starting a new one. */
    RuntimeRecoveryPort.RecoveryResult reconcile(UUID runId);
}
