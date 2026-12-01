package io.ecochain.weaver.platform.infrastructure.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.ecochain.weaver.platform.application.admission.ManagedRuntimeAuthority;
import io.ecochain.weaver.platform.application.admission.RuntimeAuthorityProvider;
import java.net.URI;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * The router must ask providers which runtime they own, in a deterministic order, and refuse a
 * runtime nobody claims instead of guessing a default.
 */
class RoutingAdmissionTest {
    private static final ManagedRuntimeAuthority.Binding PI_BINDING =
            new ManagedRuntimeAuthority.Binding(URI.create("http://pi"), UUID.randomUUID(), Set.of("sha256:" + "a".repeat(64)));
    private static final UUID RUNTIME = UUID.randomUUID();

    private final RuntimeAuthorityProvider pi = mock(RuntimeAuthorityProvider.class);
    private final RuntimeAuthorityProvider legacy = mock(RuntimeAuthorityProvider.class);

    @Test
    void routesToTheProviderThatClaimsTheRuntime() {
        when(pi.supports(RUNTIME)).thenReturn(true);
        when(pi.authority(RUNTIME)).thenReturn(PI_BINDING);

        assertThat(new RoutingManagedRuntimeAuthority(List.of(pi, legacy)).authority(RUNTIME)).isEqualTo(PI_BINDING);
        verify(pi).authority(RUNTIME);
    }

    @Test
    void fallsBackToTheCompatibilityProvider() {
        when(pi.supports(RUNTIME)).thenReturn(false);
        when(legacy.supports(RUNTIME)).thenReturn(true);
        var legacyBinding = new ManagedRuntimeAuthority.Binding(URI.create("http://legacy.example"), UUID.randomUUID(), Set.of());
        when(legacy.authority(RUNTIME)).thenReturn(legacyBinding);

        assertThat(new RoutingManagedRuntimeAuthority(List.of(pi, legacy)).authority(RUNTIME)).isEqualTo(legacyBinding);
    }

    @Test
    void refusesARuntimeNobodyClaims() {
        when(pi.supports(any())).thenReturn(false);
        when(legacy.supports(any())).thenReturn(false);

        // No compatibility fallback: a runtime nobody supports is refused, not admitted.
        assertThatThrownBy(() -> new RoutingManagedRuntimeAuthority(List.of(pi, legacy)).authority(RUNTIME))
                .isInstanceOf(io.ecochain.weaver.platform.application.publication.AgentAdmissionException.class);
    }
}
