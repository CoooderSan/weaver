package io.ecochain.weaver.platform.application.publication;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Set;
import java.util.UUID;

public final class PublicationFixtures {
    public static final String CODE = "sha256:" + "a".repeat(64);
    private PublicationFixtures() {}

    public static ObjectNode definition(String prompt) {
        return AgentAdmissionProtocol.fields(AgentAdmissionProtocol.readJson("""
                {"prompt":"placeholder","tools":["read_value"],
                 "inputSchema":{"type":"object","properties":{},"required":[],"additionalProperties":false},
                 "outputSchema":{"type":"string"}}
                """), "prompt", "tools", "inputSchema", "outputSchema").put("prompt", prompt);
    }

    public static ObjectNode catalog(UUID runtime) {
        ObjectNode document = definition("离线 fixture / report");
        document.put("schemaVersion", 1).put("kind", "agent-data").put("runtimeReleaseDigest", CODE).put("compositionId", "fixture/v1");
        String digest = WeaverCanonicalJson.digest(document);
        ObjectNode manifest = JsonNodeFactory.instance.objectNode().put("schemaVersion", 1).put("kind", "agent-data")
                .put("runtimeReleaseDigest", CODE).put("compositionId", "fixture/v1");
        ObjectNode artifact = JsonNodeFactory.instance.objectNode().put("uri", "weaver-agent-data:" + digest).put("digest", digest);
        artifact.set("manifest", manifest);
        ObjectNode catalog = JsonNodeFactory.instance.objectNode().put("schemaVersion", 1).put("runtimeId", runtime.toString())
                .put("hostStateLineageId", UUID.randomUUID().toString());
        ObjectNode composition = JsonNodeFactory.instance.objectNode().put("runtimeReleaseDigest", CODE).put("compositionId", "fixture/v1");
        composition.putArray("tools").add("read_value"); composition.putArray("requiredTools").add("read_value");
        composition.putArray("policies").add(JsonNodeFactory.instance.objectNode().put("policyId", "fixture")
                .put("policyVersion", 1).put("timeoutMs", 1000).put("maxOutputTokens", 128));
        catalog.putArray("compositions").add(composition);
        ObjectNode prebuilt = JsonNodeFactory.instance.objectNode().put("artifactId", "report-v1")
                .put("artifactDocumentCanonical", WeaverCanonicalJson.serialize(document));
        prebuilt.set("artifact", artifact); catalog.putArray("prebuiltAgents").add(prebuilt);
        catalog.put("catalogDigest", WeaverCanonicalJson.digest(catalog));
        AgentAdmissionProtocol.catalog(catalog, runtime, UUID.fromString(catalog.path("hostStateLineageId").asText()), Set.of(CODE));
        return catalog;
    }

    public static ObjectNode request(JsonNode catalog, String version, String prompt) {
        ObjectNode request = JsonNodeFactory.instance.objectNode().put("version", version);
        ObjectNode source = JsonNodeFactory.instance.objectNode().put("kind", prompt == null ? "prebuilt" : "declarative")
                .put("runtimeId", catalog.path("runtimeId").asText()).put("catalogDigest", catalog.path("catalogDigest").asText());
        if (prompt == null) source.put("artifactId", "report-v1");
        else {
            source.put("runtimeReleaseDigest", CODE).put("compositionId", "fixture/v1");
            source.set("definition", definition(prompt));
        }
        request.set("source", source);
        return request;
    }
}
