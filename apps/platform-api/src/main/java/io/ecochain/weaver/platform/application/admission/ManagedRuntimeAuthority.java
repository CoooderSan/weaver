package io.ecochain.weaver.platform.application.admission;

import java.net.URI;
import java.util.Set;
import java.util.UUID;

/** Server configuration only; browser registration is never approval. */
public interface ManagedRuntimeAuthority {
    Binding authority(UUID runtimeId);
    record Binding(URI endpoint, UUID lineageId, Set<String> codeDigests) {
        public Binding { codeDigests = Set.copyOf(codeDigests); }
    }
}
