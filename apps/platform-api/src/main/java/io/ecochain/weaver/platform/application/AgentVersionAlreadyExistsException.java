package io.ecochain.weaver.platform.application;

import java.util.UUID;

public final class AgentVersionAlreadyExistsException extends IllegalStateException {
    public AgentVersionAlreadyExistsException(UUID agentId, String version) {
        super("agent " + agentId + " already has version " + version);
    }
}
