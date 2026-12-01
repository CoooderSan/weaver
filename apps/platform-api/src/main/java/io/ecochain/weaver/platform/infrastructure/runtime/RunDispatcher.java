package io.ecochain.weaver.platform.infrastructure.runtime;

import io.ecochain.weaver.platform.domain.model.Run;
import io.ecochain.weaver.platform.application.pool.ConversationStickyService;
import io.ecochain.weaver.platform.application.runtime.RuntimeAdmissionGate;
import io.ecochain.weaver.platform.application.runtime.RuntimeCancellationRequest;
import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionRequest;
import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionStrategy;
import io.ecochain.weaver.platform.application.runtime.RuntimeDispatchSnapshotPort;
import io.ecochain.weaver.platform.domain.repository.OutboxRepository;
import io.ecochain.weaver.platform.domain.repository.PlatformRepository;
import io.ecochain.weaver.platform.domain.repository.RunRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Component
@ConditionalOnProperty(name = "weaver.platform.dispatcher.enabled", havingValue = "true")
public class RunDispatcher {
    private static final Logger LOG = LoggerFactory.getLogger(RunDispatcher.class);
    private final RunRepository runs;
    private final OutboxRepository outbox;
    private final PlatformRepository platform;
    private final RuntimeDispatchSnapshotPort snapshots;
    private final RuntimeExecutionStrategy runtime;
    private final RuntimeAdmissionGate runtimeAdmission;
    private final ConversationStickyService sticky;
    private final ObjectMapper json;
    private final Clock clock;
    private final String owner = "dispatcher-" + UUID.randomUUID();
    private final Duration leaseDuration;
    private final Duration requestTimeout;
    private final int batchSize;

    @Autowired
    public RunDispatcher(RunRepository runs, OutboxRepository outbox, PlatformRepository platform,
                         RuntimeDispatchSnapshotPort snapshots,
                         RuntimeExecutionStrategy runtime,
                         ObjectMapper json, Clock clock,
                         RuntimeAdmissionGate runtimeAdmission,
                         ConversationStickyService sticky,
                         @Value("${weaver.platform.dispatcher.lease-duration:PT30S}") Duration leaseDuration,
                         @Value("${weaver.platform.dispatcher.request-timeout:PT10S}") Duration requestTimeout,
                         @Value("${weaver.platform.dispatcher.batch-size:10}") int batchSize) {
        this.runs = runs;
        this.outbox = outbox;
        this.platform = platform;
        this.snapshots = snapshots;
        this.runtime = runtime;
        this.runtimeAdmission = runtimeAdmission;
        this.sticky = sticky;
        this.json = json;
        this.clock = clock;
        this.leaseDuration = leaseDuration;
        this.requestTimeout = requestTimeout;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${weaver.platform.dispatcher.fixed-delay:1000}")
    public void dispatchPending() {
        for (OutboxRepository.WorkItem work : claim()) {
            process(work);
        }
    }

    @Transactional
    List<OutboxRepository.WorkItem> claim() {
        return outbox.claim(owner, batchSize, leaseDuration, Instant.now(clock));
    }

    void process(OutboxRepository.WorkItem work) {
        try {
            if ("run.dispatch".equals(work.eventType())) dispatch(work);
            else if ("run.cancel".equals(work.eventType())) cancel(work);
            else throw new IllegalStateException("unsupported outbox event: " + work.eventType());
        } catch (RuntimeException failure) {
            LOG.warn("Runtime event processing failed; retrying eventId={}, eventType={}, attemptCount={}",
                    work.eventId(), work.eventType(), work.attemptCount(), failure);
            long seconds = Math.min(60, 1L << Math.min(work.attemptCount(), 6));
            outbox.retry(work.eventId(), owner, work.fencingToken(), Instant.now(clock).plusSeconds(seconds));
        }
    }

    private void dispatch(OutboxRepository.WorkItem work) {
        Instant now = Instant.now(clock);
        Run claimed = runs.claimDispatchable(work.aggregateId(), owner, leaseDuration, now).orElse(null);
        if (claimed == null) {
            Run current = platform.findRun(work.aggregateId()).orElse(null);
            if (current == null || current.status().isTerminal() || current.status().name().equals("RUNNING")) {
                outbox.publish(work.eventId(), owner, work.fencingToken(), now);
            } else {
                outbox.retry(work.eventId(), owner, work.fencingToken(), now.plus(leaseDuration));
            }
            return;
        }
        RuntimeDispatchSnapshotPort.RuntimeDispatchSnapshot snapshot = snapshots.load(claimed.id()).orElseThrow(
                () -> new IllegalStateException("dispatch data is unavailable"));
        // app sticky：热期内优先粘住首次成功的副本；NotReady 由运输层失败后清 sticky 改挂
        RuntimeExecutionRequest request = sticky.applySticky(snapshot.request());
        requireClaimedSnapshot(request, snapshot.status(), claimed);
        // Acquire a durable capability immediately before the remote side effect. Cancellation
        // intentionally bypasses this gate so an operator can drain active work.
        var acquisition = runtimeAdmission.acquire(claimed.runtimeId(), claimed.id(), request.fencingToken())
                .orElse(null);
        if (acquisition == null || !acquisition.dispatchPermitted()) {
            throw new IllegalStateException("runtime admission is closed");
        }
        var capability = acquisition.capability();
        RuntimeExecutionStrategy.DispatchOutcome outcome;
        try {
            outcome = Objects.requireNonNull(runtime.dispatch(request, requestTimeout), "runtime dispatch outcome");
        } catch (RuntimeException uncertain) {
            // Keep UNKNOWN durable: a timeout/exception may have crossed the provider side-effect boundary.
            throw uncertain;
        }
        switch (outcome.status()) {
            case RETRY_BEFORE_SIDE_EFFECT ->
                    {
                        runtimeAdmission.settle(capability, RuntimeAdmissionGate.Settlement.RETRY_BEFORE_SIDE_EFFECT);
                        throw new IllegalStateException("runtime unavailable before side effect");
                    }
            case REJECTED_BEFORE_ACCEPTANCE -> {
                if (request.fencingToken() != 1 || !platform.rejectFirstDispatch(claimed.id(), owner,
                        request.fencingToken(), claimed.stateVersion(), Instant.now(clock))) {
                    throw new IllegalStateException("runtime rejected dispatch after acceptance boundary");
                }
                runtimeAdmission.settle(capability, RuntimeAdmissionGate.Settlement.REJECTED_BEFORE_SIDE_EFFECT);
                if (!outbox.publish(work.eventId(), owner, work.fencingToken(), Instant.now(clock))) {
                    throw new IllegalStateException("outbox lease was lost after submit rejection");
                }
                return;
            }
            case ACCEPTED -> {
                if (!platform.bindAccepted(claimed.id(), owner, request.fencingToken(),
                        outcome.executionId(), Instant.now(clock))) {
                    throw new IllegalStateException("dispatch lease was lost before acceptance could be bound");
                }
                runtimeAdmission.settle(capability, RuntimeAdmissionGate.Settlement.ACCEPTED);
            }
            case RECOVERY_OWNED -> {
                // The durable journal owns reconciliation; acknowledging this outbox item prevents
                // a second dispatch while recovery determines the final acceptance state.
            }
        }
        if (!outbox.publish(work.eventId(), owner, work.fencingToken(), Instant.now(clock))) {
            throw new IllegalStateException("outbox lease was lost before publish");
        }
    }

    private void cancel(OutboxRepository.WorkItem work) {
        RuntimeDispatchSnapshotPort.RuntimeDispatchSnapshot snapshot = snapshots.load(work.aggregateId()).orElseThrow(
                () -> new IllegalStateException("cancellation dispatch data is unavailable"));
        RuntimeExecutionRequest execution = snapshot.request();
        if (!execution.runId().equals(work.aggregateId())) {
            throw new IllegalStateException("cancellation snapshot does not match the outbox run");
        }
        if (snapshot.status().isTerminal()) {
            if (!outbox.publish(work.eventId(), owner, work.fencingToken(), Instant.now(clock))) {
                throw new IllegalStateException("outbox lease was lost while settling terminal cancellation");
            }
            return;
        }
        try {
            var payload = json.readTree(work.payloadJson());
            Instant requestedAt = Instant.parse(payload.path("requestedAt").asText());
            RuntimeCancellationRequest cancelRequest = new RuntimeCancellationRequest(
                    execution, requestedAt, payload.path("reason").asText());
            RuntimeExecutionStrategy.CancelOutcome outcome = Objects.requireNonNull(
                    runtime.cancel(cancelRequest, requestTimeout),
                    "runtime cancellation outcome");
            switch (outcome.status()) {
                case RETRY_BEFORE_SIDE_EFFECT ->
                        throw new IllegalStateException("runtime unavailable before cancellation side effect");
                case CANCELLED_BEFORE_EXECUTION -> {
                    if (platform.cancelBeforeExecution(execution.runId(), execution.runStateVersion(), requestedAt)) {
                        break;
                    }
                    Run current = platform.findRun(execution.runId()).orElse(null);
                    if (current == null || current.status() != io.ecochain.weaver.platform.domain.model.RunStatus.CANCELLED) {
                        throw new IllegalStateException("cancellation could not be completed before execution");
                    }
                }
                case DELIVERED, RECOVERY_OWNED -> {
                    // Delivery or durable recovery has taken ownership; the outbox item can be acknowledged.
                }
            }
        } catch (java.io.IOException failure) {
            throw new IllegalArgumentException("invalid cancellation outbox payload", failure);
        }
        if (!outbox.publish(work.eventId(), owner, work.fencingToken(), Instant.now(clock))) {
            throw new IllegalStateException("outbox lease was lost before cancellation publish");
        }
    }

    private void requireClaimedSnapshot(RuntimeExecutionRequest request, io.ecochain.weaver.platform.domain.model.RunStatus status,
                                        Run claimed) {
        if (!request.runId().equals(claimed.id())
                || !request.deploymentRevisionId().equals(claimed.deploymentRevisionId())
                || !request.agentVersionId().equals(claimed.agentVersionId())
                || !request.runtimeId().equals(claimed.runtimeId())
                || !sameInput(request.inputJson(), claimed.inputJson())
                || request.runStateVersion() != claimed.stateVersion()
                || !Objects.equals(request.existingExecutionId(), claimed.sessionId())
                || status != claimed.status()) {
            throw new IllegalStateException("dispatch snapshot does not match the claimed run");
        }
    }

    private boolean sameInput(String actual, String expected) {
        try {
            return json.readTree(actual).equals(json.readTree(expected));
        } catch (JsonProcessingException invalidJson) {
            throw new IllegalStateException("run input is not valid JSON", invalidJson);
        }
    }
}
