package io.ecochain.weaver.platform.application.security;

import java.util.Set;

public record UserIdentity(String subject, Set<String> roles) {
    public UserIdentity { roles = Set.copyOf(roles); }
}
