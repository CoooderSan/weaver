package io.ecochain.weaver.platform.infrastructure.runtime;

import io.ecochain.weaver.platform.application.admission.ManagedRuntimeAuthority;
import io.ecochain.weaver.platform.application.admission.RuntimeAuthorityProvider;
import io.ecochain.weaver.platform.application.publication.AgentAdmissionException;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/**
 * Admission authority for the runtimes this control plane still supports.
 *
 * <p>Only registered runtime providers are consulted. A runtime no provider claims is refused
 * rather than silently admitted through a legacy path.</p>
 */
@Component
@Primary
public final class RoutingManagedRuntimeAuthority implements ManagedRuntimeAuthority {
    private final List<RuntimeAuthorityProvider> providers;

    public RoutingManagedRuntimeAuthority(List<RuntimeAuthorityProvider> providers) {
        this.providers = List.copyOf(providers);
    }

    @Override
    public Binding authority(UUID runtimeId) {
        return providers.stream()
                .filter(provider -> provider.supports(runtimeId))
                .findFirst()
                .orElseThrow(() -> new AgentAdmissionException(AgentAdmissionException.Kind.NOT_APPROVED, false))
                .authority(runtimeId);
    }
}
