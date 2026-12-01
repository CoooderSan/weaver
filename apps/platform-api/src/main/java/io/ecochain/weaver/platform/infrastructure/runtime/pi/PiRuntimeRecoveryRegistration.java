package io.ecochain.weaver.platform.infrastructure.runtime.pi;

import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryPort;

import java.util.Objects;
import java.util.UUID;

/**
 * Host-authorized registration for Pi recovery observation.
 *
 * <p>The public constructor creates an untrusted dependency-injection
 * descriptor only.  Production wiring accepts only registrations issued by
 * the package-owned factory, preventing a property or arbitrary Spring bean
 * from gaining recovery projection authority.</p>
 */
public final class PiRuntimeRecoveryRegistration {
    private static final Object HOST_AUTHORITY = new Object();
    private final RuntimeRecoveryPort recovery;
    private final Object authority;

    public PiRuntimeRecoveryRegistration(RuntimeRecoveryPort recovery) {
        this(recovery, null);
    }

    private PiRuntimeRecoveryRegistration(RuntimeRecoveryPort recovery, Object authority) {
        this.recovery = Objects.requireNonNull(recovery, "recovery");
        this.authority = authority;
    }

    static PiRuntimeRecoveryRegistration hostOwned(UUID runtimeId, PiRuntimeRecoveryTransport transport) {
        return new PiRuntimeRecoveryRegistration(
                new PiRuntimeRecoveryProvider(runtimeId, transport), HOST_AUTHORITY);
    }

    RuntimeRecoveryPort requireHostOwnedRecovery() {
        if (authority != HOST_AUTHORITY) {
            throw new IllegalArgumentException("pi recovery registration must be created by the host-owned factory");
        }
        return recovery;
    }
}
