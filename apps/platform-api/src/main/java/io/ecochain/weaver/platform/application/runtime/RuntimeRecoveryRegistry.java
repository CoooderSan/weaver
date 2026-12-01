package io.ecochain.weaver.platform.application.runtime;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Immutable, provider-keyed recovery registrations used by the shared scheduler. */
public final class RuntimeRecoveryRegistry {
    private final Map<String, RuntimeRecoveryProvider> providers;

    public RuntimeRecoveryRegistry(Collection<RuntimeRecoveryProvider> providers) {
        Objects.requireNonNull(providers, "providers");
        Map<String, RuntimeRecoveryProvider> indexed = new LinkedHashMap<>();
        for (RuntimeRecoveryProvider provider : providers) {
            Objects.requireNonNull(provider, "provider");
            if (indexed.putIfAbsent(provider.key(), provider) != null) {
                throw new IllegalArgumentException("duplicate-runtime-recovery-provider-key:" + provider.key());
            }
        }
        this.providers = Collections.unmodifiableMap(new LinkedHashMap<>(indexed));
    }

    public List<RuntimeRecoveryProvider> providers() {
        return List.copyOf(providers.values());
    }

    public RuntimeRecoveryProvider require(String key) {
        RuntimeRecoveryProvider provider = providers.get(Objects.requireNonNull(key, "key"));
        if (provider == null) throw new IllegalArgumentException("unknown-runtime-recovery-provider:" + key);
        return provider;
    }
}
