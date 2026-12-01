package io.ecochain.weaver.platform.infrastructure.runtime.pi;

import io.ecochain.weaver.platform.application.runtime.RuntimeCancellationRequest;
import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionPort;
import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionRequest;

import java.util.Objects;
import java.util.UUID;

/**
 * Provider-neutral registration seam for a Pi runtime.
 *
 * <p>This type intentionally contains no Pi SDK references.  A production
 * adapter may be registered only after its composition root has verified SDK
 * admission and host isolation.  Until then {@link #claimsRuntime(UUID)} is
 * false and dispatch/cancellation fail closed; merely constructing this port
 * must never make an unadmitted Pi runtime routable.</p>
 */
public final class PiRuntimeExecutionPort implements RuntimeExecutionPort {
    private static final Object HOST_REGISTRATION_AUTHORITY = new Object();
    private final Registration registration;

    public PiRuntimeExecutionPort(Registration registration) {
        this.registration = Objects.requireNonNull(registration, "registration");
        if (!registration.isHostOwned()) {
            throw new IllegalArgumentException("pi runtime registration must be created by the host-owned factory");
        }
    }

    /**
     * Creates the only registration accepted by the execution port.
     *
     * <p>The marker is identity-bound and cannot be supplied through a Spring
     * property, a copied record, or an arbitrary {@link Registration} bean.
     * The factory remains provider-neutral; the host still supplies all
     * admission and execution behavior.</p>
     */
    static Registration hostOwnedRegistration(Admission admission, Provider provider) {
        return new Registration(admission, provider, HOST_REGISTRATION_AUTHORITY);
    }

    @Override
    public boolean claimsRuntime(UUID runtimeId) {
        Objects.requireNonNull(runtimeId, "runtimeId");
        try {
            return registration.admitted(runtimeId) && registration.provider().ready();
        } catch (RuntimeException unavailable) {
            // Admission/readiness are an availability boundary. A broken or
            // unavailable host must never become routable merely because its
            // verifier threw while being consulted.
            return false;
        }
    }

    @Override
    public DispatchResult dispatch(RuntimeExecutionRequest request) {
        Objects.requireNonNull(request, "request");
        requireClaim(request.runtimeId());
        return requireResult(registration.provider().dispatch(request), "dispatch");
    }

    @Override
    public CancelResult cancel(RuntimeCancellationRequest request) {
        Objects.requireNonNull(request, "request");
        requireClaim(request.execution().runtimeId());
        return requireResult(registration.provider().cancel(request), "cancellation");
    }

    private void requireClaim(UUID runtimeId) {
        if (!claimsRuntime(runtimeId)) {
            throw new IllegalStateException("pi runtime provider is not admitted or ready");
        }
    }

    private static <T> T requireResult(T result, String operation) {
        if (result == null) {
            throw new IllegalStateException("pi runtime provider returned no " + operation + " outcome");
        }
        return result;
    }

    /** Immutable provider registration with an unforgeable host authority marker. */
    public static final class Registration {
        private final Admission admission;
        private final Provider provider;
        private final Object authority;

        /**
         * Builds an untrusted descriptor for compatibility and dependency
         * injection.  It deliberately cannot make a runtime routable.
         */
        public Registration(Admission admission, Provider provider) {
            this(admission, provider, null);
        }

        private Registration(Admission admission, Provider provider, Object authority) {
            this.admission = Objects.requireNonNull(admission, "admission");
            this.provider = Objects.requireNonNull(provider, "provider");
            this.authority = authority;
        }

        public Admission admission() {
            return admission;
        }

        public Provider provider() {
            return provider;
        }

        private boolean isHostOwned() {
            return authority == HOST_REGISTRATION_AUTHORITY;
        }

        boolean admitted(UUID runtimeId) {
            return admission.admitted(runtimeId);
        }
    }

    /** Admission and isolation evidence gate supplied by the composition root. */
    @FunctionalInterface
    public interface Admission {
        boolean admitted(UUID runtimeId);
    }

    /** Provider-neutral operations implemented by the separately admitted Pi host. */
    public interface Provider {
        /** True only after the host has completed admission and startup checks. */
        boolean ready();

        DispatchResult dispatch(RuntimeExecutionRequest request);

        CancelResult cancel(RuntimeCancellationRequest request);
    }
}
