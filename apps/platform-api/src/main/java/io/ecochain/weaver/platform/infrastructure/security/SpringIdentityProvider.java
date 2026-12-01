package io.ecochain.weaver.platform.infrastructure.security;

import io.ecochain.weaver.platform.application.security.IdentityProvider;
import io.ecochain.weaver.platform.application.security.UserIdentity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.stream.Collectors;

@Component
public class SpringIdentityProvider implements IdentityProvider {
    @Override
    public UserIdentity currentIdentity() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new AccessDeniedException("authenticated identity required");
        }
        Set<String> roles = authentication.getAuthorities().stream()
                .map(Object::toString).collect(Collectors.toUnmodifiableSet());
        return new UserIdentity(authentication.getName(), roles);
    }
}
