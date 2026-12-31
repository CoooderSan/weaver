package io.ecochain.weaver.platform.infrastructure.runtime.pi;

import io.ecochain.weaver.platform.application.runtime.RuntimeCancellationRequest;
import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionPort;
import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionRequest;
import io.ecochain.weaver.platform.application.runtime.RuntimeRunGateway;
import io.ecochain.weaver.platform.domain.model.RuntimeReadiness;

import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Provider-neutral Java-to-host transport bridge for the Pi execution port.
 *
 * <p>The bridge deliberately reuses the stable {@link RuntimeRunGateway}
 * wire contract. It has no Pi SDK types and does not translate Pi sessions,
 * presets, or vendor-specific fields into control-plane concepts. Ambiguous transport
 * failures propagate to the dispatcher and therefore cannot be represented
 * as a safe pre-side-effect retry.</p>
 */
final class PiRuntimeGatewayProvider implements PiRuntimeExecutionPort.Provider {
    private final RuntimeRunGateway gateway;
    private final BooleanSupplier readiness;
    private final Duration dispatchTimeout;
    private final Duration cancelTimeout;

    private PiRuntimeGatewayProvider(RuntimeRunGateway gateway,
                                     BooleanSupplier readiness,
                                     Duration dispatchTimeout,
                                     Duration cancelTimeout) {
        this.gateway = Objects.requireNonNull(gateway, "gateway");
        this.readiness = Objects.requireNonNull(readiness, "readiness");
        this.dispatchTimeout = positive(dispatchTimeout, "dispatchTimeout");
        this.cancelTimeout = positive(cancelTimeout, "cancelTimeout");
    }

    /**
     * Registers a host using the durable readiness receipt already issued by
     * the platform challenge flow.  No boolean/property can bypass this
     * overload: unknown, expired, malformed, or runtime-mismatched receipts
     * keep the provider fenced.
     */
    static PiRuntimeExecutionPort.Registration hostRegistration(
            Predicate<UUID> admittedRuntime,
            RuntimeRunGateway gateway,
            Supplier<RuntimeReadiness.Receipt> receipt,
            Supplier<RuntimeReadiness.Challenge> expectedChallenge,
            Supplier<PiRuntimeReadinessAttestation.ReceiptReference> hostObservation,
            UUID runtimeId,
            Clock clock,
            Duration maxReadinessAge,
            Duration dispatchTimeout,
            Duration cancelTimeout) {
        Objects.requireNonNull(receipt, "receipt");
        Objects.requireNonNull(expectedChallenge, "expectedChallenge");
        Objects.requireNonNull(admittedRuntime, "admittedRuntime");
        Objects.requireNonNull(hostObservation, "hostObservation");
        Objects.requireNonNull(runtimeId, "runtimeId");
        Objects.requireNonNull(clock, "clock");
        Objects.requireNonNull(maxReadinessAge, "maxReadinessAge");
        var provider = new PiRuntimeGatewayProvider(gateway, () -> attestedReady(
                        receipt, expectedChallenge, hostObservation, runtimeId, clock, maxReadinessAge),
                dispatchTimeout, cancelTimeout);
        return PiRuntimeExecutionPort.hostOwnedRegistration(admittedRuntime::test, provider);
    }

    /**
     * Composes dispatch, cancellation and readiness observation through one
     * fixed-endpoint host transport. This prevents an admitted registration
     * from checking one host while dispatching a Run to another endpoint.
     */
    static PiRuntimeExecutionPort.Registration httpHostRegistration(
            Predicate<UUID> admittedRuntime,
            PiRuntimeHttpTransport transport,
            Supplier<RuntimeReadiness.Receipt> receipt,
            Supplier<RuntimeReadiness.Challenge> expectedChallenge,
            UUID runtimeId,
            Clock clock,
            Duration maxReadinessAge,
            Duration dispatchTimeout,
            Duration cancelTimeout) {
        Objects.requireNonNull(transport, "transport");
        return hostRegistration(admittedRuntime, transport, receipt, expectedChallenge,
                transport::readinessReceipt, runtimeId, clock, maxReadinessAge,
                dispatchTimeout, cancelTimeout);
    }

    /**
     * Development composition for a host that intentionally does not expose
     * the production readiness-attestation protocol.  The host is still
     * fenced to one immutable Runtime identity and endpoint; readiness is
     * observed through the host health boundary before every dispatch.
     */
    static PiRuntimeExecutionPort.Registration developmentHttpHostRegistration(
            Predicate<UUID> admittedRuntime,
            PiRuntimeHttpTransport transport,
            UUID runtimeId,
            Duration dispatchTimeout,
            Duration cancelTimeout) {
        Objects.requireNonNull(transport, "transport");
        Objects.requireNonNull(runtimeId, "runtimeId");
        var provider = new PiRuntimeGatewayProvider(transport, transport::probeReady,
                dispatchTimeout, cancelTimeout);
        return PiRuntimeExecutionPort.hostOwnedRegistration(admittedRuntime::test, provider);
    }

    private static boolean attestedReady(
            Supplier<RuntimeReadiness.Receipt> receipt,
            Supplier<RuntimeReadiness.Challenge> expectedChallenge,
            Supplier<PiRuntimeReadinessAttestation.ReceiptReference> hostObservation,
            UUID runtimeId, Clock clock, Duration maxReadinessAge) {
        try {
            return PiRuntimeReadinessAttestation.isFreshReady(
                    receipt.get(), hostObservation.get(), expectedChallenge.get(), runtimeId, clock, maxReadinessAge);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    @Override
    public boolean ready() {
        return readiness.getAsBoolean();
    }

    @Override
    public RuntimeExecutionPort.DispatchResult dispatch(RuntimeExecutionRequest request) {
        Objects.requireNonNull(request, "request");
        try {
            RuntimeRunGateway.Accepted accepted = gateway.submit(request, dispatchTimeout);
            return new RuntimeExecutionPort.DispatchResult(
                    accepted.executionId(), RuntimeExecutionPort.DispatchDisposition.ACCEPTED);
        } catch (RuntimeRunGateway.SubmitRejectedException rejected) {
            return new RuntimeExecutionPort.DispatchResult(
                    null, RuntimeExecutionPort.DispatchDisposition.REJECTED_BEFORE_ACCEPTANCE);
        } catch (RuntimeRunGateway.SubmitNotAcceptedException unavailable) {
            return new RuntimeExecutionPort.DispatchResult(
                    null, RuntimeExecutionPort.DispatchDisposition.RETRY_BEFORE_SIDE_EFFECT);
        }
    }

    @Override
    public RuntimeExecutionPort.CancelResult cancel(RuntimeCancellationRequest request) {
        Objects.requireNonNull(request, "request");
        gateway.cancel(request.execution(), request.requestedAt(), request.reason(), cancelTimeout);
        return new RuntimeExecutionPort.CancelResult(RuntimeExecutionPort.CancelDisposition.DELIVERED);
    }

    private static Duration positive(Duration value, String label) {
        Objects.requireNonNull(value, label);
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(label + " must be positive");
        }
        return value;
    }
}
