package io.ecochain.weaver.platform.application.publication;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;

/** Temporary fail-closed boundary until managed deployment admission is implemented. */
public final class ManagedArtifactGuard {
    private ManagedArtifactGuard() {}

    public static void requireLegacy(URI uri, JsonNode manifest, PublicationException.Kind failure) {
        if ((uri != null && "weaver-agent-data".equalsIgnoreCase(uri.getScheme()))
                || (manifest != null && "agent-data".equals(manifest.path("kind").asText()))) {
            throw new PublicationException(failure);
        }
    }
}
