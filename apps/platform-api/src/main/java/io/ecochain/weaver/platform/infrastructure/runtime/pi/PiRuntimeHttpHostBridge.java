package io.ecochain.weaver.platform.infrastructure.runtime.pi;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.domain.model.RuntimeReadiness;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Atomic composition root for the control-plane HTTP bridge to one isolated Pi host.
 *
 * <p>Execution, readiness and recovery are deliberately bound to the same fixed
 * endpoint, workload credential and Runtime identity.  Callers cannot assemble
 * an admitted execution provider against one host while observing recovery from
 * another.  The bridge exposes only Weaver's provider-neutral registrations;
 * no Pi package or vendor session type crosses this boundary.</p>
 */
public final class PiRuntimeHttpHostBridge {
    private PiRuntimeHttpHostBridge() {
    }

    public static Registrations register(
            ObjectMapper json,
            Predicate<UUID> admittedRuntime,
            Supplier<RuntimeReadiness.Receipt> receipt,
            Supplier<RuntimeReadiness.Challenge> expectedChallenge,
            UUID runtimeId,
            URI endpoint,
            URI callbackBaseUrl,
            String platformToken,
            Clock clock,
            Duration maxReadinessAge,
            Duration connectTimeout,
            Duration readinessTimeout,
            Duration dispatchTimeout,
            Duration cancelTimeout,
            Duration recoveryTimeout) {
        Objects.requireNonNull(json, "json");
        Objects.requireNonNull(admittedRuntime, "admittedRuntime");
        Objects.requireNonNull(receipt, "receipt");
        Objects.requireNonNull(expectedChallenge, "expectedChallenge");
        Objects.requireNonNull(runtimeId, "runtimeId");

        var executionTransport = new PiRuntimeHttpTransport(
                json, endpoint, callbackBaseUrl, platformToken, connectTimeout, readinessTimeout);
        var recoveryTransport = new PiRuntimeHttpRecoveryTransport(
                json, runtimeId, endpoint, platformToken, connectTimeout, recoveryTimeout);
        var execution = PiRuntimeGatewayProvider.httpHostRegistration(
                admittedRuntime, executionTransport, receipt, expectedChallenge, runtimeId,
                clock, maxReadinessAge, dispatchTimeout, cancelTimeout);
        var recovery = PiRuntimeRecoveryRegistration.hostOwned(runtimeId, recoveryTransport);
        return new Registrations(execution, recovery);
    }

    /** Host-authorized registrations consumed by {@link PiRuntimeConfiguration}. */
    public record Registrations(
            PiRuntimeExecutionPort.Registration execution,
            PiRuntimeRecoveryRegistration recovery) {
        public Registrations {
            Objects.requireNonNull(execution, "execution");
            Objects.requireNonNull(recovery, "recovery");
        }
    }
}
