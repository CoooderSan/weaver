package io.ecochain.weaver.platform.application.runtime;

/**
 * Provider-neutral authority selected by the control-plane persistence snapshot.
 *
 * <p>The routing strategy must honor this immutable decision instead of
 * reloading provider-specific persistence data after a run has been claimed.</p>
 */
public enum RuntimeBindingAuthority {
    GATEWAY,
    DURABLE_EXECUTION_PORT
}
