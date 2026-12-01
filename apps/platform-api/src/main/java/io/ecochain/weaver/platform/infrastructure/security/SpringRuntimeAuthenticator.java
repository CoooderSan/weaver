package io.ecochain.weaver.platform.infrastructure.security;

import io.ecochain.weaver.platform.application.security.RuntimeAuthenticator;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
public class SpringRuntimeAuthenticator implements RuntimeAuthenticator {
    @Override
    public void requireRuntime(UUID runtimeId) {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || !authentication.getName().equals("runtime:" + runtimeId)) {
            throw new AccessDeniedException("runtime identity mismatch");
        }
    }
}
