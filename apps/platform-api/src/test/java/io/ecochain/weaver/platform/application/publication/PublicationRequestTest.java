package io.ecochain.weaver.platform.application.publication;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;

class PublicationRequestTest {
    @Test void externalCodeRequiresExactRuntimeApprovalAndClosedDescriptor() {
        UUID agent = UUID.randomUUID();
        var catalog = PublicationFixtures.catalog(UUID.randomUUID());
        var descriptor = PublicationFixtures.withCodeArtifact(catalog);
        var request = PublicationFixtures.request(catalog, "version-1", "report");
        var definition = (ObjectNode) request.path("source").path("definition");
        definition.set("codeArtifact", descriptor);
        var approved = PublicationRequest.parse(agent, request.toString()).approve(catalog);
        assertThat(WeaverCanonicalJson.parse(approved.canonical()).get("codeArtifact")).isEqualTo(descriptor);
        descriptor.put("manifestDigest", "sha256:" + "f".repeat(64));
        var changed = PublicationRequest.parse(agent, request.toString()).approve(catalog);
        assertThat(approved.artifact().get("digest")).isNotEqualTo(changed.artifact().get("digest"));
        for (String key : new String[]{"format", "platform", "harness", "harnessVersion", "nodeVersion",
                "nodeModuleAbi", "digest", "manifestDigest", "url", "token"}) {
            definition.set("codeArtifact", descriptor.deepCopy().put(key, "invalid"));
            assertThatThrownBy(() -> PublicationRequest.parse(agent, request.toString()))
                    .hasMessage("publication-invalid-request");
        }
        for (var incompatible : java.util.List.of(descriptor.deepCopy().put("platform", "linux-arm64"),
                descriptor.deepCopy().put("nodeModuleAbi", "136"),
                descriptor.deepCopy().put("digest", "sha256:" + "1".repeat(64)))) {
            definition.set("codeArtifact", incompatible);
            assertThatThrownBy(() -> PublicationRequest.parse(agent, request.toString()).approve(catalog))
                    .hasMessage("publication-source-not-approved");
        }
        definition.set("codeArtifact", descriptor);
        ((ObjectNode) catalog.path("compositions").get(0)).remove("codeArtifactTarget");
        assertThatThrownBy(() -> PublicationRequest.parse(agent, request.toString()).approve(catalog))
                .hasMessage("publication-source-not-approved");
    }

    @Test void runCodeIsReservedExceptForAnExplicitPrebuiltOnlyArtifact() {
        UUID agent = UUID.randomUUID();
        var approvedCatalog = runCodeCatalog("prebuilt-only");
        assertThatCode(() -> PublicationRequest.parse(agent,
                PublicationFixtures.request(approvedCatalog, "v1", null).toString()).approve(approvedCatalog))
                .doesNotThrowAnyException();

        JsonNode artifact = approvedCatalog.path("prebuiltAgents").get(0).path("artifact");
        String canonical = approvedCatalog.path("prebuiltAgents").get(0).path("artifactDocumentCanonical").asText();
        JsonNode approval = approvedCatalog.path("compositions").get(0);
        assertThatThrownBy(() -> AgentAdmissionProtocol.approvedArtifact(artifact, canonical, approval))
                .isInstanceOf(IllegalArgumentException.class);

        ObjectNode declaration = PublicationFixtures.definition("declarative");
        declaration.putArray("tools").add("run_code");
        assertThatThrownBy(() -> AgentAdmissionProtocol.definition(declaration))
                .isInstanceOf(IllegalArgumentException.class);

        for (String mode : new String[]{null, "declarative"}) {
            assertThatThrownBy(() -> runCodeCatalog(mode)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void publicationModesAreExactOptionalAndNeverDefaultedInCatalogIdentity() {
        UUID runtime = UUID.randomUUID(); var legacy = PublicationFixtures.catalog(runtime);
        String original = WeaverCanonicalJson.serialize(legacy);
        for (String mode : new String[]{null, "declarative", "prebuilt-only"}) {
            var catalog = legacy.deepCopy();
            if (mode != null) ((ObjectNode) catalog.path("compositions").get(0)).put("publicationMode", mode);
            catalog.remove("catalogDigest"); catalog.put("catalogDigest", WeaverCanonicalJson.digest(catalog));
            var validated = AgentAdmissionProtocol.catalog(catalog, runtime,
                    UUID.fromString(catalog.path("hostStateLineageId").asText()), java.util.Set.of(PublicationFixtures.CODE));
            assertThat(WeaverCanonicalJson.serialize(validated)).isEqualTo(WeaverCanonicalJson.serialize(catalog));
            if (mode == null) assertThat(WeaverCanonicalJson.serialize(validated)).isEqualTo(original);
            else assertThat(validated.path("catalogDigest")).isNotEqualTo(legacy.path("catalogDigest"));
        }
        for (String invalid : new String[]{"null", "true", "1", "[]", "{}", "\"unknown\"", "\"\""}) {
            var catalog = legacy.deepCopy();
            ((ObjectNode) catalog.path("compositions").get(0)).set("publicationMode", AgentAdmissionProtocol.readJson(invalid));
            catalog.remove("catalogDigest"); catalog.put("catalogDigest", WeaverCanonicalJson.digest(catalog));
            assertThatThrownBy(() -> AgentAdmissionProtocol.catalog(catalog, runtime,
                    UUID.fromString(catalog.path("hostStateLineageId").asText()), java.util.Set.of(PublicationFixtures.CODE)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void fixedPresetRejectsEvenIdenticalDeclarativeDataButAcceptsPrebuilt() {
        UUID agent = UUID.randomUUID(); var catalog = PublicationFixtures.catalog(UUID.randomUUID());
        ((ObjectNode) catalog.path("compositions").get(0)).put("publicationMode", "prebuilt-only");
        catalog.remove("catalogDigest"); catalog.put("catalogDigest", WeaverCanonicalJson.digest(catalog));
        var prebuilt = PublicationRequest.parse(agent, PublicationFixtures.request(catalog, "v1", null).toString()).approve(catalog);
        assertThat(prebuilt.artifact().path("manifest").path("kind").asText()).isEqualTo("agent-data");
        assertThat(prebuilt.artifact().path("uri").asText()).startsWith("weaver-agent-data:sha256:");
        assertThatThrownBy(() -> PublicationRequest.parse(agent,
                PublicationFixtures.request(catalog, "v2", "离线 fixture / report").toString()).approve(catalog))
                .hasMessage("publication-source-not-approved");
    }

    @Test void bothPathsHaveIdenticalCanonicalContentAndRejectStaleCatalog() {
        UUID agent = UUID.randomUUID(); var catalog = PublicationFixtures.catalog(UUID.randomUUID());
        var prebuilt = PublicationRequest.parse(agent, PublicationFixtures.request(catalog, "v1", null).toString()).approve(catalog);
        var declarative = PublicationRequest.parse(agent, PublicationFixtures.request(catalog, "v2", "离线 fixture / report").toString()).approve(catalog);
        assertThat(declarative.canonical()).isEqualTo(prebuilt.canonical());
        ObjectNode stale = PublicationFixtures.request(catalog, "v3", "report");
        ((ObjectNode) stale.get("source")).put("catalogDigest", "sha256:" + "b".repeat(64));
        assertThatThrownBy(() -> PublicationRequest.parse(agent, stale.toString()).approve(catalog))
                .isInstanceOf(PublicationException.class).hasMessage("publication-catalog-stale");
    }

    @Test void requestRejectsDuplicatesUnknownFieldsControlsAndPrecisionLoss() {
        UUID agent = UUID.randomUUID(); var catalog = PublicationFixtures.catalog(UUID.randomUUID());
        String valid = PublicationFixtures.request(catalog, "v1", "fixture").toString();
        for (String invalid : new String[]{ valid.replace("\"version\":\"v1\"", "\"version\":\"v1\",\"version\":\"v2\""),
                valid.replace("\"version\":\"v1\"", "\"version\":\"v1\\u0000\""),
                valid.replace("\"version\":\"v1\"", "\"version\":\"v1\",\"unknown\":true"),
                valid.replace("\"type\":\"string\"", "\"type\":\"integer\",\"enum\":[1.000000000000000001]"),
                valid.replace("\"type\":\"string\"", "\"type\":\"integer\",\"enum\":[9007199254740992]") })
            assertThatThrownBy(() -> PublicationRequest.parse(agent, invalid)).hasMessage("publication-invalid-request");
    }

    @Test void versionPreservesUnicodeAndBoundsUtf16WithoutControls() {
        UUID agent = UUID.randomUUID(); var catalog = PublicationFixtures.catalog(UUID.randomUUID());
        for (String version : new String[]{"English-v1", "中文版本", "😀", "😀".repeat(50), "v".repeat(100), new String(Character.toChars(0x10ffff))})
            assertThat(PublicationRequest.parse(agent, PublicationFixtures.request(catalog, version, null).toString()).version()).isEqualTo(version);
        for (String version : new String[]{"😀".repeat(51), "v".repeat(101), "v\n", "v\u0000", "v\u001f", "v\u007f", "v\u009f"})
            assertThatThrownBy(() -> PublicationRequest.parse(agent, PublicationFixtures.request(catalog, version, null).toString()))
                    .hasMessage("publication-invalid-request");
    }

    /**
     * 空的 catalog tools 仍是预置能力的空允许集，不能靠它发布远程工具名。远程 MCP 走 remoteMcpSlots
     */
    @Test void emptyHostToolListDoesNotAdmitARemoteToolName() {
        UUID agent = UUID.randomUUID();
        ObjectNode catalog = PublicationFixtures.catalog(UUID.randomUUID());
        ObjectNode composition = (ObjectNode) catalog.path("compositions").get(0);
        composition.putArray("tools");
        composition.putArray("requiredTools");
        catalog.remove("catalogDigest");
        catalog.put("catalogDigest", WeaverCanonicalJson.digest(catalog));
        ObjectNode empty = PublicationFixtures.request(catalog, "v1", "quote widget");
        ((ObjectNode) empty.path("source")).put("catalogDigest", catalog.path("catalogDigest").asText());
        ((ObjectNode) empty.path("source").path("definition")).putArray("tools");
        var approved = PublicationRequest.parse(agent, empty.toString()).approve(catalog);
        assertThat(AgentAdmissionProtocol.readJson(approved.canonical()).path("tools")).isEmpty();

        ObjectNode remote = PublicationFixtures.request(catalog, "v2", "quote widget");
        ((ObjectNode) remote.path("source")).put("catalogDigest", catalog.path("catalogDigest").asText());
        ((ObjectNode) remote.path("source").path("definition")).putArray("tools").add("get_quote");
        assertThatThrownBy(() -> PublicationRequest.parse(agent, remote.toString()).approve(catalog))
                .hasMessage("publication-source-not-approved");
    }

    @Test void capabilityAndSchemaBoundsAreSharedWithAdmission() {
        UUID agent = UUID.randomUUID(); var catalog = PublicationFixtures.catalog(UUID.randomUUID());
        for (String modification : new String[]{"tools", "schema", "prompt", "required"}) {
            ObjectNode request = PublicationFixtures.request(catalog, "v1", "report");
            ObjectNode definition = (ObjectNode) request.path("source").path("definition");
            switch (modification) {
                case "tools" -> definition.putArray("tools");
                case "schema" -> ((ObjectNode) definition.get("inputSchema")).put("$ref", "https://forbidden.invalid");
                case "prompt" -> definition.put("prompt", "\u00a0\ufeff");
                default -> ((ObjectNode) definition.get("inputSchema")).remove("required");
            }
            assertThatThrownBy(() -> PublicationRequest.parse(agent, request.toString()).approve(catalog))
                    .hasMessage("publication-source-not-approved");
        }
    }

    private static ObjectNode runCodeCatalog(String publicationMode) {
        ObjectNode catalog = PublicationFixtures.catalog(UUID.randomUUID());
        ObjectNode composition = (ObjectNode) catalog.path("compositions").get(0);
        if (publicationMode != null) composition.put("publicationMode", publicationMode);
        composition.putArray("tools").add("read_value").add("run_code");
        ObjectNode prebuilt = (ObjectNode) catalog.path("prebuiltAgents").get(0);
        ObjectNode document = (ObjectNode) AgentAdmissionProtocol.readJson(prebuilt.path("artifactDocumentCanonical").asText());
        document.putArray("tools").add("read_value").add("run_code");
        String digest = WeaverCanonicalJson.digest(document);
        ((ObjectNode) prebuilt.path("artifact")).put("uri", "weaver-agent-data:" + digest).put("digest", digest);
        prebuilt.put("artifactDocumentCanonical", WeaverCanonicalJson.serialize(document));
        catalog.remove("catalogDigest");
        catalog.put("catalogDigest", WeaverCanonicalJson.digest(catalog));
        AgentAdmissionProtocol.catalog(catalog, UUID.fromString(catalog.path("runtimeId").asText()),
                UUID.fromString(catalog.path("hostStateLineageId").asText()), java.util.Set.of(PublicationFixtures.CODE));
        return catalog;
    }
}
