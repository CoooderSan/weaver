package io.ecochain.weaver.platform.application.publication;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import static io.ecochain.weaver.platform.application.publication.AgentAdmissionProtocol.*;

/** Immutable external code identity. Locations and credentials are resolved outside the document. */
final class CodeArtifact {
    private static final String VERSION = "(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)";
    static final String FIELD = "codeArtifact";
    static final String APPROVED = "approvedCodeArtifactDigests";
    static final String TARGET = "codeArtifactTarget";

    private CodeArtifact() {}

    static void definitionShape(JsonNode value) {
        if (value != null && value.has(FIELD)) {
            fields(value, "prompt", "tools", "inputSchema", "outputSchema", FIELD);
            descriptor(value.get(FIELD));
        } else fields(value, "prompt", "tools", "inputSchema", "outputSchema");
    }

    static void documentShape(JsonNode value) {
        if (value.has(FIELD)) {
            fields(value, "schemaVersion", "kind", "runtimeReleaseDigest", "compositionId",
                    "prompt", "tools", "inputSchema", "outputSchema", FIELD);
            descriptor(value.get(FIELD));
        } else fields(value, "schemaVersion", "kind", "runtimeReleaseDigest", "compositionId",
                "prompt", "tools", "inputSchema", "outputSchema");
    }

    static void target(JsonNode value) {
        fields(value, "format", "harness", "harnessVersion", "platform", "nodeVersion", "nodeModuleAbi");
        if (!string(value.get("format"), 32).equals("weaver-node-v1")
                || !string(value.get("harness"), 32).equals("pi-durable")
                || !string(value.get("harnessVersion"), 128).matches(VERSION)
                || !string(value.get("platform"), 32).matches("(linux|darwin|win32)-(x64|arm64)")
                || !string(value.get("nodeVersion"), 128).matches(VERSION)
                || !string(value.get("nodeModuleAbi"), 6).matches("[1-9][0-9]{0,5}"))
            throw new IllegalArgumentException("Invalid code artifact target");
    }

    static java.util.Set<String> approvedDigests(JsonNode composition) {
        var approved = strings(composition.get(APPROVED), 128, true);
        if (approved.isEmpty()) throw new IllegalArgumentException("Missing approved code artifact");
        for (String entry : approved) digest(entry);
        return approved;
    }

    private static ObjectNode descriptor(JsonNode value) {
        ObjectNode target = fields(value, "format", "harness", "harnessVersion", "platform", "nodeVersion",
                "nodeModuleAbi", "digest", "manifestDigest").deepCopy();
        digest(string(target.remove("digest"), 71));
        digest(string(target.remove("manifestDigest"), 71));
        target(target);
        return target;
    }

    static void requireCompatible(JsonNode document, JsonNode approval) {
        if (!document.has(FIELD)) return;
        if (!"declarative".equals(approval.path("publicationMode").asText())
                || !descriptor(document.get(FIELD)).equals(approval.get(TARGET))
                || !approvedDigests(approval).contains(document.path(FIELD).path("digest").asText()))
            throw new IllegalArgumentException("Incompatible code artifact");
    }
}
