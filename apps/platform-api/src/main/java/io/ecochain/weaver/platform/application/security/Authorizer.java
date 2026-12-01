package io.ecochain.weaver.platform.application.security;

public interface Authorizer {
    void require(String action, String resourceType, String resourceId);
}
