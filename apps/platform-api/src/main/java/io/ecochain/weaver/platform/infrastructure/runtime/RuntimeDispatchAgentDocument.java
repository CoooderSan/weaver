package io.ecochain.weaver.platform.infrastructure.runtime;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.ecochain.weaver.platform.application.publication.AgentAdmissionProtocol;
import io.ecochain.weaver.platform.application.publication.WeaverCanonicalJson;
import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionRequest;

/**
 * Puts the admitted agent document on the wire.
 *
 * <p>Shared by every dispatch path so that a runtime which executes agents cannot be reached
 * by one transport and not another; absent means the Run is not bound to an agent.</p>
 */
public final class RuntimeDispatchAgentDocument {
    private RuntimeDispatchAgentDocument() {}

    public static void put(ObjectNode body, RuntimeExecutionRequest dispatch) {
        if (dispatch.hasAgentDocument()) {
            String canonical = dispatch.agentDocumentCanonical();
            ObjectNode agent = body.putObject("agent").put("documentCanonical", canonical);
            var document = WeaverCanonicalJson.parse(canonical);
            if (document.has("codeArtifact")) {
                // Legacy Hosts reject unknown agent keys. Never silently run a code-bearing
                // document as a plain prompt when a rolling deployment still routes to one.
                var value = document.path("codeArtifact").path("digest");
                agent.put("codeArtifactDigest", AgentAdmissionProtocol.digest(value.textValue()));
            }
        }
    }
}
