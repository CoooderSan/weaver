package io.ecochain.weaver.platform.infrastructure.runtime;

import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryPort;
import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryProvider;
import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Provider-neutral scheduler for durable recovery candidates. */
@Component
public final class RuntimeRecoveryWorker {
    private static final Logger LOG = LoggerFactory.getLogger(RuntimeRecoveryWorker.class);
    private final RuntimeRecoveryRegistry registry;
    private final Clock clock;
    private final int batchSize;

    public RuntimeRecoveryWorker(List<RuntimeRecoveryProvider> providers,
                                 Clock clock,
                                 @Value("${weaver.platform.runtime.recovery.batch-size:32}") int batchSize) {
        if (batchSize < 1 || batchSize > 1_024) throw new IllegalArgumentException("invalid-runtime-recovery-batch-size");
        this.registry = new RuntimeRecoveryRegistry(Objects.requireNonNull(providers, "providers"));
        this.clock = Objects.requireNonNull(clock, "clock");
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${weaver.platform.runtime.recovery.fixed-delay:2000}")
    public void recover() {
        for (RuntimeRecoveryProvider provider : registry.providers()) {
            recoverProvider(provider);
        }
    }

    private void recoverProvider(RuntimeRecoveryProvider provider) {
        List<java.util.UUID> candidates;
        try {
            candidates = provider.recovery().recoveryCandidates(batchSize);
        } catch (RuntimeException error) {
            LOG.warn("runtime recovery candidate scan failed provider={} type={}", provider.key(), error.getClass().getSimpleName());
            return;
        }
        if (candidates == null) {
            LOG.warn("runtime recovery candidate scan returned null provider={}", provider.key());
            return;
        }
        int failures = 0;
        for (var runId : candidates) {
            if (runId == null) {
                failures++;
                continue;
            }
            try {
                RuntimeRecoveryPort.RecoveryResult result = Objects.requireNonNull(
                        provider.recovery().recover(runId),
                        "runtime recovery returned null result");
                if (!runId.equals(result.runId())) {
                    throw new IllegalStateException("runtime recovery returned a different Run identity");
                }
                provider.projection().project(result, Instant.now(clock));
            } catch (RuntimeException error) {
                failures++;
            }
        }
        if (failures > 0) {
            LOG.warn("runtime recovery candidates failed provider={} count={} batch={}",
                    provider.key(), failures, candidates.size());
        }
    }
}
