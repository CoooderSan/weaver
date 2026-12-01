package io.ecochain.weaver.platform.application.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.util.List;
import org.junit.jupiter.api.Test;

class RuntimeRecoveryRegistryTest {
    @Test
    void indexesTwoProviderPairsWithoutSelectingRawPortBeansByType() {
        RuntimeRecoveryProvider legacy = provider("legacy");
        RuntimeRecoveryProvider pi = provider("pi");

        RuntimeRecoveryRegistry registry = new RuntimeRecoveryRegistry(List.of(legacy, pi));

        assertThat(registry.providers()).containsExactly(legacy, pi);
        assertThat(registry.require("legacy")).isSameAs(legacy);
        assertThat(registry.require("pi")).isSameAs(pi);
    }

    @Test
    void rejectsDuplicateProviderKeysInsteadOfSilentlyCrossWiringAdapters() {
        assertThatThrownBy(() -> new RuntimeRecoveryRegistry(List.of(provider("legacy"), provider("legacy"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("duplicate-runtime-recovery-provider-key:legacy");
    }

    private RuntimeRecoveryProvider provider(String key) {
        return new RuntimeRecoveryProvider(key, mock(RuntimeRecoveryPort.class),
                mock(RuntimeRecoveryProjection.class));
    }
}
