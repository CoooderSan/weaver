package io.ecochain.weaver.platform.application.runtime;

import java.util.Optional;
import java.util.UUID;

/**
 * Provider-neutral authority for server-owned runtime identity facts.
 * Implementations must return empty when the runtime is not claimed by the
 * provider; they must not perform discovery or network calls.
 */
@FunctionalInterface
public interface TrustedRuntimeIdentityAuthority {
    Optional<String> runtimeInstanceId(UUID runtimeId);
}
