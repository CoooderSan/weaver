package io.ecochain.weaver.platform.application.security;

import java.util.UUID;

public interface RuntimeAuthenticator {
    void requireRuntime(UUID runtimeId);
}
