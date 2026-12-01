package io.ecochain.weaver.platform.domain.model;

import java.net.URI;

public record StudioMetadata(boolean enabled, URI baseUrl, String sessionDeepLink, String navigationVersion) {
    public StudioMetadata {
        sessionDeepLink = sessionDeepLink == null ? "none" : sessionDeepLink;
        if (enabled && baseUrl == null) throw new IllegalArgumentException("enabled Studio requires baseUrl");
        if (!sessionDeepLink.equals("none") && !sessionDeepLink.equals("weaver-v1")) {
            throw new IllegalArgumentException("unsupported Studio navigation contract");
        }
    }
}
