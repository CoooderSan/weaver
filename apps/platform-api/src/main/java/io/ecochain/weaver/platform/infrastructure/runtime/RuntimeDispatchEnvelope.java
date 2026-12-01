package io.ecochain.weaver.platform.infrastructure.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionRequest;

/**
 * Builds the part of a dispatch every runtime adapter shares.
 *
 * <p>The identity, artifact and input fields are contract, not transport detail; keeping one
 * builder means a new transport cannot quietly omit one of them.</p>
 */
public final class RuntimeDispatchEnvelope {
    private RuntimeDispatchEnvelope() {}

    public static ObjectNode body(ObjectMapper json, RuntimeExecutionRequest dispatch, String callbackBaseUrl)
            throws java.io.IOException {
        JsonNode manifest = json.readTree(dispatch.manifestJson());
        JsonNode input = json.readTree(dispatch.inputJson());
        ObjectNode body = json.createObjectNode();
        body.put("runId", dispatch.runId().toString());
        body.put("deploymentRevisionId", dispatch.deploymentRevisionId().toString());
        body.put("agentVersionId", dispatch.agentVersionId().toString());
        // runtimeId is how a callback is matched back to the Run that allowed it.
        body.put("runtimeId", dispatch.runtimeId().toString());
        body.putObject("artifact")
                .put("uri", dispatch.artifactUri())
                .put("digest", dispatch.artifactDigest())
                .set("manifest", manifest);
        body.set("input", input);
        body.put("callbackBaseUrl", callbackBaseUrl);
        return body;
    }
}
