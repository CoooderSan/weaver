package io.ecochain.weaver.platform.application.invocation;

import java.time.Instant;
import java.util.UUID;

public interface InvocationKeyBindings {
    String findKey(UUID deploymentId);
    UUID findDeployment(String invocationKey);
    boolean insert(UUID deploymentId, String invocationKey, Instant createdAt);
}
