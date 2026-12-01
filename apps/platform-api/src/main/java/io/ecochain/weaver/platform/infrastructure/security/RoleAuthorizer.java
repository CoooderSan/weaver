package io.ecochain.weaver.platform.infrastructure.security;

import io.ecochain.weaver.platform.application.security.Authorizer;
import io.ecochain.weaver.platform.application.security.IdentityProvider;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;

@Component
public class RoleAuthorizer implements Authorizer {
    private final IdentityProvider identities;

    public RoleAuthorizer(IdentityProvider identities) { this.identities = identities; }

    @Override
    public void require(String action, String resourceType, String resourceId) {
        var identity = identities.currentIdentity();
        if (!identity.roles().contains("ROLE_PLATFORM_USER")) {
            throw new AccessDeniedException("identity cannot " + action + " " + resourceType);
        }
    }
}
