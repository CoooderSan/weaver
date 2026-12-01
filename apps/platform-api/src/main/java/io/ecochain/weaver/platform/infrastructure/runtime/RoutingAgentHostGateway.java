package io.ecochain.weaver.platform.infrastructure.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import io.ecochain.weaver.platform.application.publication.AgentAdmissionException;
import io.ecochain.weaver.platform.application.publication.AgentHostGateway;
import io.ecochain.weaver.platform.application.publication.AgentHostGatewayProvider;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/**
 * Routes host-gateway access to the provider that claims the runtime.
 *
 * <p>The application layer depends only on {@link AgentHostGateway}; a backend plugs in by
 * implementing {@link AgentHostGatewayProvider} and declaring which runtimes it supports. A
 * runtime no provider claims fails closed instead of falling back to a path nobody can run.</p>
 */
@Component
@Primary
public final class RoutingAgentHostGateway implements AgentHostGateway {
    private final List<AgentHostGatewayProvider> providers;

    public RoutingAgentHostGateway(List<AgentHostGatewayProvider> providers) {
        this.providers = List.copyOf(providers);
    }

    private AgentHostGatewayProvider forRuntime(UUID runtimeId) {
        return providers.stream()
                .filter(provider -> provider.supports(runtimeId))
                .findFirst()
                .orElseThrow(() -> new AgentAdmissionException(AgentAdmissionException.Kind.NOT_APPROVED, false));
    }

    @Override
    public JsonNode catalog(UUID runtimeId) {
        return forRuntime(runtimeId).catalog(runtimeId);
    }

    @Override
    public Installation put(UUID runtimeId, String canonicalBundle) {
        return forRuntime(runtimeId).put(runtimeId, canonicalBundle);
    }

    @Override
    public JsonNode get(UUID runtimeId, String canonicalBundle) {
        return forRuntime(runtimeId).get(runtimeId, canonicalBundle);
    }
}
