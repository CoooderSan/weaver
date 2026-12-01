package io.ecochain.weaver.platform.application.admission;

import com.fasterxml.jackson.databind.JsonNode;
import io.ecochain.weaver.platform.application.publication.AgentAdmissionProtocol;
import io.ecochain.weaver.platform.domain.model.ReleaseReadinessIdentity;

import java.util.Optional;

/**
 * Derives the release readiness identity from wired documents.
 *
 * <p>Both sources carry the same tuple: the Agent manifest
 * ({@code runtimeReleaseDigest} + artifact digest) and the admission bundle
 * ({@code runtimeReleaseDigest} + {@code artifact.digest}). Invalid input yields
 * an empty result so callers fail closed instead of admitting on a malformed
 * document.</p>
 */
public final class ReleaseReadinessIdentities {
    private ReleaseReadinessIdentities() {
    }

    public static Optional<ReleaseReadinessIdentity> fromManifest(JsonNode manifest, String artifactDigest) {
        if (manifest == null || !manifest.isObject()) return Optional.empty();
        try {
            String release = AgentAdmissionProtocol.digest(
                    AgentAdmissionProtocol.string(manifest.get("runtimeReleaseDigest"), 71));
            return Optional.of(new ReleaseReadinessIdentity(release, artifactDigest));
        } catch (RuntimeException invalid) {
            return Optional.empty();
        }
    }

    public static Optional<ReleaseReadinessIdentity> fromBundle(JsonNode bundle) {
        if (bundle == null || !bundle.isObject()) return Optional.empty();
        try {
            String release = AgentAdmissionProtocol.digest(
                    AgentAdmissionProtocol.string(bundle.get("runtimeReleaseDigest"), 71));
            JsonNode artifact = bundle.get("artifact");
            if (artifact == null || !artifact.isObject()) return Optional.empty();
            String artifactDigest = AgentAdmissionProtocol.digest(
                    AgentAdmissionProtocol.string(artifact.get("digest"), 71));
            return Optional.of(new ReleaseReadinessIdentity(release, artifactDigest));
        } catch (RuntimeException invalid) {
            return Optional.empty();
        }
    }
}
