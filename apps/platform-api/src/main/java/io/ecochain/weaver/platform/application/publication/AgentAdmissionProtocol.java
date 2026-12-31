package io.ecochain.weaver.platform.application.publication;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeFormatterBuilder;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Java consumer of contracts/platform admission schemas, with digest/binding semantic checks. */
public final class AgentAdmissionProtocol {
    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(33)
                    .maxStringLength(WeaverCanonicalJson.MAX_BYTES).maxNameLength(WeaverCanonicalJson.MAX_BYTES)
                    .maxNumberLength(32).build()).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS, DeserializationFeature.USE_BIG_INTEGER_FOR_INTS).build();

    private AgentAdmissionProtocol() {}

    public static JsonNode readJson(String text) {
        require(text != null && text.length() <= WeaverCanonicalJson.MAX_BYTES
                && text.getBytes(StandardCharsets.UTF_8).length <= WeaverCanonicalJson.MAX_BYTES);
        try {
            JsonNode value = JSON.readTree(text);
            // Shared traversal enforces integer, Unicode, byte/depth/node limits after parsing.
            return WeaverCanonicalJson.parse(WeaverCanonicalJson.serialize(value));
        } catch (IOException | IllegalArgumentException failure) { throw new IllegalArgumentException("Invalid admission data"); }
    }

    public static ObjectNode fields(JsonNode node, String... fields) {
        require(node != null && node.isObject() && node.size() == fields.length);
        for (String field : fields) require(node.has(field));
        return (ObjectNode) node;
    }

    public static String string(JsonNode value, int max) {
        require(value != null && value.isTextual() && !value.textValue().isEmpty() && value.textValue().length() <= max);
        return value.textValue();
    }

    public static UUID uuid(JsonNode value) {
        String text = string(value, 36);
        require(text.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"));
        return UUID.fromString(text);
    }

    public static String digest(String value) {
        require(value != null && value.matches("sha256:[a-f0-9]{64}"));
        return value;
    }

    private static String identifier(JsonNode node) {
        String value = string(node, 128);
        require(value.matches("[a-zA-Z0-9][a-zA-Z0-9._:@/-]{0,127}"));
        return value;
    }

    public static Set<String> strings(JsonNode node, int max, boolean sorted) {
        require(node != null && node.isArray() && node.size() <= max);
        var values = new HashSet<String>();
        String previous = null;
        for (JsonNode entry : node) {
            String value = string(entry, 128);
            require(values.add(value) && (!sorted || previous == null || previous.compareTo(value) < 0));
            previous = value;
        }
        return Set.copyOf(values);
    }

    private static Set<String> tools(JsonNode node, boolean sorted) {
        Set<String> values = strings(node, 128, sorted);
        for (JsonNode tool : node) require(!identifier(tool).equals("run_code"));
        return values;
    }

    private static Set<String> prebuiltTools(JsonNode node, boolean sorted) {
        Set<String> values = strings(node, 128, sorted);
        for (JsonNode tool : node) identifier(tool);
        return values;
    }

    private static void positive(JsonNode value) {
        require(value != null && value.isIntegralNumber() && value.longValue() > 0
                && value.longValue() <= 9007199254740991L);
    }

    private static void policy(JsonNode value) {
        fields(value, "policyId", "policyVersion", "timeoutMs", "maxOutputTokens");
        identifier(value.get("policyId"));
        for (String field : List.of("policyVersion", "timeoutMs", "maxOutputTokens")) positive(value.get(field));
    }

    private static void version(JsonNode value) { require(value != null && value.isIntegralNumber() && value.longValue() == 1); }

    private static void artifact(JsonNode value, String code, String composition, String documentText) {
        fields(value, "uri", "digest", "manifest");
        String dataDigest = digest(string(value.get("digest"), 71));
        require(string(value.get("uri"), 89).equals("weaver-agent-data:" + dataDigest));
        JsonNode manifest = fields(value.get("manifest"), "schemaVersion", "kind", "runtimeReleaseDigest", "compositionId");
        version(manifest.get("schemaVersion"));
        require(manifest.path("kind").asText().equals("agent-data")
                && manifest.path("runtimeReleaseDigest").asText().equals(code)
                && manifest.path("compositionId").asText().equals(composition));
        JsonNode document = WeaverCanonicalJson.parse(documentText);
        CodeArtifact.documentShape(document);
        version(document.get("schemaVersion"));
        require(document.path("kind").asText().equals("agent-data")
                && document.path("runtimeReleaseDigest").asText().equals(code)
                && document.path("compositionId").asText().equals(composition)
                && WeaverCanonicalJson.digest(document).equals(dataDigest)
                && !string(document.get("prompt"), 64000).matches("[\\s\\p{Zs}\\u2028\\u2029\\uFEFF]*"));
        tools(document.get("tools"), true);
        schema(document.get("inputSchema"), 0);
        schema(document.get("outputSchema"), 0);
    }

    private static void schema(JsonNode node, int depth) {
        require(depth <= 16 && node != null && node.isObject());
        String type = string(node.get("type"), 7);
        Set<String> permitted;
        switch (type) {
            case "object" -> {
                permitted = Set.of("type", "properties", "required", "additionalProperties");
                require(node.has("additionalProperties") && node.get("additionalProperties").isBoolean()
                        && !node.get("additionalProperties").booleanValue());
                JsonNode properties = node.get("properties");
                require(properties != null && properties.isObject() && properties.size() <= 128);
                properties.elements().forEachRemaining(child -> schema(child, depth + 1));
                JsonNode required = node.get("required");
                require(required != null && required.isArray() && required.size() <= 128);
                var unique = new HashSet<String>();
                for (JsonNode key : required)
                    require(key.isTextual() && properties.has(key.textValue()) && unique.add(key.textValue()));
            }
            case "array" -> { permitted = Set.of("type", "items"); schema(node.get("items"), depth + 1); }
            case "string", "integer", "boolean", "null" -> {
                permitted = Set.of("type", "enum");
                if (node.has("enum")) {
                    JsonNode values = node.get("enum");
                    require(values.isArray() && !values.isEmpty() && values.size() <= 128);
                    var unique = new HashSet<String>();
                    for (JsonNode value : values) {
                        require(switch (type) {
                            case "string" -> value.isTextual();
                            case "integer" -> value.isIntegralNumber();
                            case "boolean" -> value.isBoolean();
                            default -> value.isNull();
                        });
                        require(unique.add(WeaverCanonicalJson.serialize(value)));
                    }
                }
            }
            default -> throw new IllegalArgumentException("Invalid admission data");
        }
        node.fieldNames().forEachRemaining(field -> require(permitted.contains(field)));
    }

    /** Reuse the same bounded Agent grammar for publication and Host admission. */
    public static void definition(JsonNode definition) {
        CodeArtifact.definitionShape(definition);
        require(!string(definition.get("prompt"), 64000).matches("[\\s\\p{Zs}\\u2028\\u2029\\uFEFF]*"));
        tools(definition.get("tools"), true);
        schema(definition.get("inputSchema"), 0);
        schema(definition.get("outputSchema"), 0);
    }

    /**
     * 只核对 agent-data 文档与 composition 审批集。
     * document.tools 必须是 approval.tools 的子集，且包含 approval.requiredTools。
     * 空的 approval.tools 仍是空允许集。本方法不判断 Deployment toolAllowlist，也不注册宿主工具
     */
    public static void approvedArtifact(JsonNode value, String documentText, JsonNode approval) {
        String code = digest(string(approval.get("runtimeReleaseDigest"), 71));
        String composition = identifier(approval.get("compositionId"));
        artifact(value, code, composition, documentText);
        JsonNode document = WeaverCanonicalJson.parse(documentText);
        CodeArtifact.requireCompatible(document, approval);
        Set<String> selected = tools(document.get("tools"), true);
        require(tools(approval.get("tools"), false).containsAll(selected)
                && selected.containsAll(tools(approval.get("requiredTools"), false)));
    }

    /** Allows the reserved Code Mode tool only for an operator-declared fixed composition. */
    public static void approvedPrebuiltArtifact(JsonNode value, String documentText, JsonNode approval) {
        require(approval != null && approval.path("publicationMode").asText().equals("prebuilt-only"));
        String code = digest(string(approval.get("runtimeReleaseDigest"), 71));
        String composition = identifier(approval.get("compositionId"));
        fields(value, "uri", "digest", "manifest");
        String dataDigest = digest(string(value.get("digest"), 71));
        require(string(value.get("uri"), 89).equals("weaver-agent-data:" + dataDigest));
        JsonNode manifest = fields(value.get("manifest"), "schemaVersion", "kind", "runtimeReleaseDigest", "compositionId");
        version(manifest.get("schemaVersion"));
        require(manifest.path("kind").asText().equals("agent-data")
                && manifest.path("runtimeReleaseDigest").asText().equals(code)
                && manifest.path("compositionId").asText().equals(composition));
        JsonNode document = WeaverCanonicalJson.parse(documentText);
        fields(document, "schemaVersion", "kind", "runtimeReleaseDigest", "compositionId", "prompt", "tools", "inputSchema", "outputSchema");
        version(document.get("schemaVersion"));
        require(document.path("kind").asText().equals("agent-data")
                && document.path("runtimeReleaseDigest").asText().equals(code)
                && document.path("compositionId").asText().equals(composition)
                && WeaverCanonicalJson.digest(document).equals(dataDigest)
                && !string(document.get("prompt"), 64000).matches("[\\s\\p{Zs}\\u2028\\u2029\\uFEFF]*"));
        Set<String> selected = prebuiltTools(document.get("tools"), true);
        schema(document.get("inputSchema"), 0);
        schema(document.get("outputSchema"), 0);
        require(prebuiltTools(approval.get("tools"), false).containsAll(selected)
                && selected.containsAll(prebuiltTools(approval.get("requiredTools"), false)));
    }

    public static JsonNode bundle(String canonical, UUID runtime, UUID lineage, Set<String> codeDigests) {
        ObjectNode value = fields(WeaverCanonicalJson.parse(canonical), "schemaVersion", "runtimeId", "deploymentRevisionId",
                "agentVersionId", "artifact", "artifactDocumentCanonical", "runtimeReleaseDigest", "compositionId",
                "policy", "expectedHostStateLineageId", "requestDigest");
        version(value.get("schemaVersion"));
        require(uuid(value.get("runtimeId")).equals(runtime) && uuid(value.get("expectedHostStateLineageId")).equals(lineage));
        uuid(value.get("deploymentRevisionId")); uuid(value.get("agentVersionId"));
        String code = digest(string(value.get("runtimeReleaseDigest"), 71));
        require(codeDigests.contains(code));
        String composition = identifier(value.get("compositionId"));
        ObjectNode identity = value.deepCopy();
        identity.remove("requestDigest");
        require(WeaverCanonicalJson.digest(identity).equals(digest(string(value.get("requestDigest"), 71))));
        artifact(value.get("artifact"), code, composition, string(value.get("artifactDocumentCanonical"), WeaverCanonicalJson.MAX_BYTES));
        policy(value.get("policy"));
        return value;
    }

    public static JsonNode receipt(JsonNode response, JsonNode bundle) {
        require(response != null && response.isObject());
        ObjectNode expected = ((ObjectNode) bundle).deepCopy();
        JsonNode document = WeaverCanonicalJson.parse(string(expected.remove("artifactDocumentCanonical"),
                WeaverCanonicalJson.MAX_BYTES));
        // A legacy host can echo requestDigest without understanding or loading the extension.
        if (document.has(CodeArtifact.FIELD)) {
            expected.set("codeArtifactDigest", document.get(CodeArtifact.FIELD).get("digest"));
        }
        expected.set("hostStateLineageId", expected.remove("expectedHostStateLineageId"));
        String time = string(response.get("admittedAt"), 24);
        require(time.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\\.[0-9]{3}Z")
                && new DateTimeFormatterBuilder().appendInstant(3).toFormatter().format(Instant.parse(time)).equals(time));
        expected.put("admittedAt", time);
        require(WeaverCanonicalJson.serialize(expected).equals(WeaverCanonicalJson.serialize(response)));
        return response.deepCopy();
    }

    public static JsonNode catalog(JsonNode value, UUID runtime, UUID lineage, Set<String> codeDigests) {
        fields(value, "schemaVersion", "runtimeId", "hostStateLineageId", "compositions", "prebuiltAgents", "catalogDigest");
        version(value.get("schemaVersion"));
        require(uuid(value.get("runtimeId")).equals(runtime) && uuid(value.get("hostStateLineageId")).equals(lineage));
        ObjectNode identity = ((ObjectNode) value).deepCopy();
        identity.remove("catalogDigest");
        require(WeaverCanonicalJson.digest(identity).equals(digest(string(value.get("catalogDigest"), 71))));
        JsonNode compositions = value.get("compositions");
        require(compositions.isArray() && !compositions.isEmpty() && compositions.size() <= 128);
        var codes = new HashSet<String>();
        var approvals = new HashMap<String, JsonNode>();
        String previousComposition = null;
        for (JsonNode composition : compositions) {
            boolean prebuiltOnly = false;
            if (composition.has(CodeArtifact.TARGET)) {
                CodeArtifact.target(composition.get(CodeArtifact.TARGET));
                CodeArtifact.approvedDigests(composition);
                require(composition.path("publicationMode").asText().equals("declarative"));
            }
            if (composition.has("publicationMode")) {
                if (composition.has(CodeArtifact.TARGET)) {
                    fields(composition, "runtimeReleaseDigest", "compositionId", "tools", "requiredTools",
                            "policies", "publicationMode", CodeArtifact.TARGET, CodeArtifact.APPROVED);
                } else fields(composition, "runtimeReleaseDigest", "compositionId", "tools", "requiredTools", "policies", "publicationMode");
                String mode = string(composition.get("publicationMode"), 13);
                require(mode.equals("prebuilt-only") || mode.equals("declarative"));
                prebuiltOnly = mode.equals("prebuilt-only");
            } else {
                fields(composition, "runtimeReleaseDigest", "compositionId", "tools", "requiredTools", "policies");
            }
            String code = digest(string(composition.get("runtimeReleaseDigest"), 71));
            codes.add(code);
            String name = identifier(composition.get("compositionId"));
            String sortKey = WeaverCanonicalJson.serialize(JSON.createArrayNode().add(code).add(name));
            require(previousComposition == null || previousComposition.compareTo(sortKey) < 0);
            previousComposition = sortKey;
            require(approvals.put(code + "|" + name, composition) == null);
            Set<String> allowed = prebuiltOnly
                    ? prebuiltTools(composition.get("tools"), true)
                    : tools(composition.get("tools"), true);
            Set<String> required = prebuiltOnly
                    ? prebuiltTools(composition.get("requiredTools"), true)
                    : tools(composition.get("requiredTools"), true);
            require(allowed.containsAll(required));
            JsonNode policies = composition.get("policies");
            require(policies.isArray() && !policies.isEmpty() && policies.size() <= 128);
            var unique = new HashSet<String>();
            String previousPolicy = null;
            for (JsonNode maximum : policies) {
                policy(maximum);
                String policyKey = WeaverCanonicalJson.serialize(JSON.createArrayNode()
                        .add(maximum.get("policyId")).add(maximum.get("policyVersion")));
                require(previousPolicy == null || previousPolicy.compareTo(policyKey) < 0);
                previousPolicy = policyKey;
                require(unique.add(maximum.path("policyId").asText() + "|" + maximum.path("policyVersion").asText()));
            }
        }
        require(codes.equals(codeDigests));
        JsonNode agents = value.get("prebuiltAgents");
        require(agents.isArray() && agents.size() <= 128);
        var agentIds = new HashSet<String>();
        String previousAgent = null;
        for (JsonNode agent : agents) {
            fields(agent, "artifactId", "artifact", "artifactDocumentCanonical");
            String agentId = identifier(agent.get("artifactId"));
            require(agentIds.add(agentId) && (previousAgent == null || previousAgent.compareTo(agentId) < 0));
            previousAgent = agentId;
            JsonNode manifest = agent.path("artifact").path("manifest");
            String code = digest(string(manifest.get("runtimeReleaseDigest"), 71));
            String composition = identifier(manifest.get("compositionId"));
            JsonNode approval = approvals.get(code + "|" + composition);
            require(approval != null);
            String text = string(agent.get("artifactDocumentCanonical"), WeaverCanonicalJson.MAX_BYTES);
            if (approval.path("publicationMode").asText().equals("prebuilt-only"))
                approvedPrebuiltArtifact(agent.get("artifact"), text, approval);
            else approvedArtifact(agent.get("artifact"), text, approval);
        }
        return value.deepCopy();
    }

    private static void require(boolean condition) {
        if (!condition) throw new IllegalArgumentException("Invalid admission data");
    }
}
