package io.ecochain.weaver.platform.application.admission;

import com.fasterxml.jackson.databind.JsonNode;
import io.ecochain.weaver.platform.application.publication.AgentAdmissionProtocol;
import io.ecochain.weaver.platform.application.publication.WeaverCanonicalJson;
import java.net.URI;
import java.util.Set;
import java.util.UUID;

/** Server configuration only; browser registration is never approval. */
public interface ManagedRuntimeAuthority {
    Binding authority(UUID runtimeId);
    record Binding(URI endpoint, UUID lineageId, Set<String> codeDigests, String catalogCanonical) {
        public Binding(URI endpoint, UUID lineageId, Set<String> codeDigests) {
            this(endpoint, lineageId, codeDigests, null);
        }

        public Binding { codeDigests = Set.copyOf(codeDigests); }

        /** A release digest alone cannot attest current permission for an extension. */
        public void requireCurrentApproval(UUID runtimeId, JsonNode bundle) {
            String text = bundle.path("artifactDocumentCanonical").textValue();
            // Pi supplies a live catalog for both declarative and extension deployments.
            if (catalogCanonical == null && !WeaverCanonicalJson.parse(text).has("codeArtifact")) return;
            if (catalogCanonical == null) throw new IllegalArgumentException("Missing code approvals");
            var catalog = AgentAdmissionProtocol.catalog(WeaverCanonicalJson.parse(catalogCanonical),
                    runtimeId, lineageId, codeDigests);
            var artifact = bundle.path("artifact");
            var approval = DeploymentCreationService.findApproval(catalog, artifact.path("manifest"));
            AgentAdmissionProtocol.approvedArtifact(artifact, text, approval);
            if (!DeploymentCreationService.policyAllowed(approval, bundle.path("policy"))) {
                throw new IllegalArgumentException("Policy no longer approved");
            }
        }
    }
}
