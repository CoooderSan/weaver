package io.ecochain.weaver.platform.infrastructure.runtime;

import com.fasterxml.jackson.databind.node.ObjectNode;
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
            body.putObject("agent").put("documentCanonical", dispatch.agentDocumentCanonical());
        }
    }
}
