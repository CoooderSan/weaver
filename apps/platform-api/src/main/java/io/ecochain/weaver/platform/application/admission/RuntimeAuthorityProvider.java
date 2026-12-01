package io.ecochain.weaver.platform.application.admission;

import java.util.UUID;

/**
 * One admission authority that can answer for the runtimes it owns.
 *
 * <p>Runtimes differ in where their host state and runnable releases come from, so the router
 * asks each provider whether it owns a runtime instead of importing a provider-specific class.
 * An implementation lives next to the adapter it belongs to, which keeps the execution surface
 * (Pi) free of compatibility imports.</p>
 */
public interface RuntimeAuthorityProvider {
    /** True when this provider is the authority for the runtime. */
    boolean supports(UUID runtimeId);

    /** The binding for a runtime this provider supports. */
    ManagedRuntimeAuthority.Binding authority(UUID runtimeId);
}
