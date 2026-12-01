package io.ecochain.weaver.platform.application.runtime;

import io.ecochain.weaver.platform.domain.model.RunStatus;

import java.util.Optional;
import java.util.UUID;

/**
 * Provider-neutral, single-read snapshot used by dispatch and cancellation.
 *
 * <p>The implementation obtains fence/state, existing execution identity, status and binding
 * authority together. Provider-specific binding details remain in infrastructure.</p>
 */
public interface RuntimeDispatchSnapshotPort {
    Optional<RuntimeDispatchSnapshot> load(UUID runId);

    record RuntimeDispatchSnapshot(RuntimeExecutionRequest request, RunStatus status) {
        public RuntimeDispatchSnapshot {
            if (request == null) throw new IllegalArgumentException("request is required");
            if (status == null) throw new IllegalArgumentException("status is required");
        }
    }
}
