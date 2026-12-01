package io.ecochain.weaver.platform.application.admission;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.ecochain.weaver.platform.domain.model.ReleaseReadinessIdentity;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReleaseReadinessIdentitiesTest {
    private static final String RELEASE = "sha256:" + "a".repeat(64);
    private static final String ARTIFACT = "sha256:" + "b".repeat(64);
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void derivesIdentityFromManifestAndArtifactDigest() {
        ObjectNode manifest = json.createObjectNode().put("runtimeReleaseDigest", RELEASE);
        var identity = ReleaseReadinessIdentities.fromManifest(manifest, ARTIFACT).orElseThrow();
        assertThat(identity.runtimeReleaseDigest()).isEqualTo(RELEASE);
        assertThat(identity.artifactDigest()).isEqualTo(ARTIFACT);
        assertThat(identity.canonical()).isEqualTo(RELEASE + "|" + ARTIFACT);
    }

    @Test
    void derivesIdentityFromAdmissionBundle() {
        ObjectNode bundle = json.createObjectNode().put("runtimeReleaseDigest", RELEASE);
        bundle.putObject("artifact").put("digest", ARTIFACT);
        var identity = ReleaseReadinessIdentities.fromBundle(bundle).orElseThrow();
        assertThat(identity).isEqualTo(new ReleaseReadinessIdentity(RELEASE, ARTIFACT));
    }

    @Test
    void invalidDocumentsYieldEmptySoCallersFailClosed() {
        assertThat(ReleaseReadinessIdentities.fromManifest(json.createObjectNode(), ARTIFACT)).isEmpty();
        assertThat(ReleaseReadinessIdentities.fromManifest(json.createObjectNode()
                .put("runtimeReleaseDigest", "not-a-digest"), ARTIFACT)).isEmpty();
        assertThat(ReleaseReadinessIdentities.fromManifest(null, ARTIFACT)).isEmpty();
        assertThat(ReleaseReadinessIdentities.fromBundle(json.createObjectNode()
                .put("runtimeReleaseDigest", RELEASE))).isEmpty();
        assertThat(ReleaseReadinessIdentities.fromBundle(json.createObjectNode()
                .put("runtimeReleaseDigest", RELEASE).putObject("artifact").put("digest", "x"))).isEmpty();
    }

    @Test
    void identityRejectsNonDigestValuesAndHasStableCanonicalKey() {
        assertThatThrownBy(() -> new ReleaseReadinessIdentity("x", ARTIFACT))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReleaseReadinessIdentity(RELEASE, null))
                .isInstanceOf(NullPointerException.class);
        assertThat(new ReleaseReadinessIdentity(RELEASE, ARTIFACT))
                .isEqualTo(new ReleaseReadinessIdentity(RELEASE, ARTIFACT));
    }
}
