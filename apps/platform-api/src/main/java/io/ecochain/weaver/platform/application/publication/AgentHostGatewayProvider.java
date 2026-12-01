package io.ecochain.weaver.platform.application.publication;

import java.util.UUID;

/**
 * Provider seam for host gateways.
 *
 * <p>The control plane depends on {@link AgentHostGateway}; a backend plugs in by implementing
 * this interface and declaring which runtimes it supports. Routing stays in the infrastructure
 * layer so a new execution base can be added without touching the application contract.</p>
 */
public interface AgentHostGatewayProvider extends AgentHostGateway {
    /** True when this provider can host the given runtime. */
    boolean supports(UUID runtimeId);
}
