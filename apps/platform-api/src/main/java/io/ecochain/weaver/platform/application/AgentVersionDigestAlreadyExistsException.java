package io.ecochain.weaver.platform.application;

import java.util.UUID;

public final class AgentVersionDigestAlreadyExistsException extends IllegalStateException {
    public AgentVersionDigestAlreadyExistsException(UUID agentId, String digest) {
        super("agent " + agentId + " already has an artifact with digest " + digest);
    }
}
