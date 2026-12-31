package io.ecochain.weaver.platform.infrastructure.runtime;

import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionPort;
import io.ecochain.weaver.platform.application.runtime.RuntimeBindingAuthority;
import io.ecochain.weaver.platform.application.runtime.RuntimeCancellationRequest;
import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionRequest;
import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionStrategy;
import io.ecochain.weaver.platform.application.runtime.RuntimeRunGateway;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Additive compatibility adapter that routes existing gateway and journal
 * implementations behind one provider-neutral execution strategy.
 *
 * <p>Provider-specific routing stays here so the dispatcher depends on only
 * one stable execution boundary.</p>
 */
@Component
public final class RoutingRuntimeExecutionStrategy implements RuntimeExecutionStrategy {
    private final RuntimeRunGateway gateway;
    private final List<RuntimeExecutionPort> journalRuntimes;

    @Autowired
    public RoutingRuntimeExecutionStrategy(@Qualifier("runtimeAdapterClient") RuntimeRunGateway gateway,
                                           @Nullable List<? extends RuntimeExecutionPort> journalRuntimes) {
        this.gateway = Objects.requireNonNull(gateway, "gateway");
        this.journalRuntimes = journalRuntimes == null ? List.of() : List.copyOf(journalRuntimes);
    }

    /** Explicit constructor retained for tests and non-Spring adapters. */
    public RoutingRuntimeExecutionStrategy(RuntimeRunGateway gateway,
                                           Optional<? extends RuntimeExecutionPort> journalRuntime) {
        this(gateway, Objects.requireNonNull(journalRuntime, "journalRuntime")
                .<List<? extends RuntimeExecutionPort>>map(List::of)
                .orElseGet(List::of));
    }

    @Override
    public DispatchOutcome dispatch(RuntimeExecutionRequest request, Duration timeout) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(timeout, "timeout");
        if (request.bindingAuthority() == RuntimeBindingAuthority.DURABLE_EXECUTION_PORT) {
            RuntimeExecutionPort executor = requireClaimingJournalRuntime(request);
            RuntimeExecutionPort.DispatchResult result = executor.dispatch(request);
            if (result == null) {
                throw new IllegalStateException("journal dispatch returned no outcome");
            }
            return switch (result.disposition()) {
                case ACCEPTED -> new DispatchOutcome(DispatchStatus.ACCEPTED, result.executionId());
                case REJECTED_BEFORE_ACCEPTANCE -> new DispatchOutcome(DispatchStatus.REJECTED_BEFORE_ACCEPTANCE, null);
                case RETRY_BEFORE_SIDE_EFFECT -> new DispatchOutcome(DispatchStatus.RETRY_BEFORE_SIDE_EFFECT, null);
                case RECOVERY_OWNED -> new DispatchOutcome(DispatchStatus.RECOVERY_OWNED, result.executionId());
            };
        }
        if (!claimingJournalRuntimes(request.runtimeId()).isEmpty()) {
            throw new IllegalStateException("journal runtime deployment binding is unavailable");
        }
        try {
            RuntimeRunGateway.Accepted accepted = gateway.submit(request, timeout);
            return new DispatchOutcome(DispatchStatus.ACCEPTED, accepted.executionId());
        } catch (RuntimeRunGateway.SubmitNotAcceptedException unavailable) {
            return new DispatchOutcome(DispatchStatus.RETRY_BEFORE_SIDE_EFFECT, null);
        } catch (RuntimeRunGateway.SubmitRejectedException rejected) {
            return new DispatchOutcome(DispatchStatus.REJECTED_BEFORE_ACCEPTANCE, null);
        }
    }

    @Override
    public CancelOutcome cancel(RuntimeCancellationRequest request, Duration timeout) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(timeout, "timeout");
        RuntimeExecutionRequest execution = request.execution();
        if (execution.bindingAuthority() == RuntimeBindingAuthority.DURABLE_EXECUTION_PORT) {
            RuntimeExecutionPort executor = requireClaimingJournalRuntime(execution);
            RuntimeExecutionPort.CancelResult result = executor.cancel(request);
            if (result == null) {
                throw new IllegalStateException("journal cancellation returned no outcome");
            }
            return new CancelOutcome(switch (result.disposition()) {
                case RETRY_BEFORE_SIDE_EFFECT -> CancelStatus.RETRY_BEFORE_SIDE_EFFECT;
                case CANCELLED_BEFORE_EXECUTION -> CancelStatus.CANCELLED_BEFORE_EXECUTION;
                case RECOVERY_OWNED -> CancelStatus.RECOVERY_OWNED;
                case DELIVERED -> CancelStatus.DELIVERED;
            });
        }
        if (!claimingJournalRuntimes(execution.runtimeId()).isEmpty()) {
            throw new IllegalStateException("journal runtime deployment binding is unavailable");
        }
        gateway.cancel(execution, request.requestedAt(), request.reason(), timeout);
        return new CancelOutcome(CancelStatus.DELIVERED);
    }

    private void requireJournalRuntime() {
        if (journalRuntimes.isEmpty()) {
            throw new IllegalStateException("journal runtime execution is disabled");
        }
    }

    private RuntimeExecutionPort requireClaimingJournalRuntime(RuntimeExecutionRequest request) {
        requireJournalRuntime();
        List<RuntimeExecutionPort> claimants = claimingJournalRuntimes(request.runtimeId());
        if (claimants.isEmpty()) {
            throw new IllegalStateException("persisted runtime binding does not match the configured executor");
        }
        if (claimants.size() > 1) {
            throw new IllegalStateException("multiple runtime executors claim the persisted runtime binding");
        }
        return claimants.getFirst();
    }

    private List<RuntimeExecutionPort> claimingJournalRuntimes(UUID runtimeId) {
        return journalRuntimes.stream().filter(runtime -> runtime.claimsRuntime(runtimeId)).toList();
    }

}
