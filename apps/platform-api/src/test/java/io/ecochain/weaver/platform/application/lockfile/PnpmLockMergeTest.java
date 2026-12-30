package io.ecochain.weaver.platform.application.lockfile;

import com.fasterxml.jackson.databind.JsonNode;
import io.ecochain.weaver.platform.domain.model.LockContribution;
import io.ecochain.weaver.platform.domain.model.LockSourceKind;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/**
 * T9 合成夹具：去重、多版本共存、同 key integrity 冲突
 */
class PnpmLockMergeTest {
    /** The optional Go offline integration test consumes this exact emitted file. */
    @Test
    void emitsFrozenBuilderInputFromTwoIndependentProjects() throws IOException {
        Path examples = Path.of("../../packages/agent-release/examples");
        var a = PnpmLockDocuments.parse(Files.readString(examples.resolve("agent-a/pnpm-lock.yaml")));
        var b = PnpmLockDocuments.parse(Files.readString(examples.resolve("agent-b/pnpm-lock.yaml")));
        var merged = PnpmLockMerge.merge(List.of(
                new PnpmLockMerge.Source(LockSourceKind.PLATFORM, a),
                new PnpmLockMerge.Source(LockSourceKind.AGENT_VERSION, b)));
        var actual = PnpmLockDocuments.parse(merged.yaml());
        assertThat(actual).isEqualTo(merged.document());
        assertThat(actual.at("/importers/./dependencies/ansi-regex__6.4.0/version").textValue())
                .isEqualTo("ansi-regex@6.4.0");
        Files.writeString(Path.of("target/merged-pnpm-lock.yaml"), merged.yaml());
    }

    @Test
    void unionsIdenticalPackageKeysOnce() {
        var left = PnpmLockDocuments.parse(LockfileFixtures.singlePackage("foo", "1.0.0", "sha512-same"));
        var right = PnpmLockDocuments.parse(LockfileFixtures.singlePackage("foo", "1.0.0", "sha512-same"));
        PnpmLockMerge.Result merged = PnpmLockMerge.merge(List.of(
                new PnpmLockMerge.Source(LockSourceKind.PLATFORM, left),
                new PnpmLockMerge.Source(LockSourceKind.AGENT_VERSION, right)));
        assertThat(merged.document().path("packages").size()).isEqualTo(1);
        assertThat(merged.document().path("packages").has("foo@1.0.0")).isTrue();
        assertThat(merged.document().path("importers").path(".").path("dependencies").path("foo").path("specifier").asText())
                .isEqualTo("1.0.0");
        assertThat(merged.yaml()).doesNotContain("pnpm install");
        assertThat(merged.stateDigest()).startsWith("sha256:");
    }

    @Test
    void keepsMultipleVersionsWithAlias() {
        var v1 = PnpmLockDocuments.parse(LockfileFixtures.singlePackage("foo", "1.0.0", "sha512-one"));
        var v2 = PnpmLockDocuments.parse(LockfileFixtures.singlePackage("foo", "2.0.0", "sha512-two"));
        PnpmLockMerge.Result merged = PnpmLockMerge.merge(List.of(
                new PnpmLockMerge.Source(LockSourceKind.PLATFORM, v1),
                new PnpmLockMerge.Source(LockSourceKind.AGENT_VERSION, v2)));
        JsonNode deps = merged.document().path("importers").path(".").path("dependencies");
        assertThat(merged.document().path("packages").size()).isEqualTo(2);
        assertThat(deps.path("foo").path("specifier").asText()).isEqualTo("1.0.0");
        assertThat(deps.path("foo__2.0.0").path("specifier").asText()).isEqualTo("npm:foo@2.0.0");
        assertThat(deps.path("foo__2.0.0").path("version").asText()).isEqualTo("foo@2.0.0");
        assertThat(PnpmLockDocuments.parse(merged.yaml())).isEqualTo(merged.document());
        assertThat(PnpmLockDocuments.parse(merged.yaml()).get("lockfileVersion").isTextual()).isTrue();
    }

    @Test
    void generatedAliasKeepsPeerContextAndCannotOverrideExplicitDependency() {
        var platform = new PnpmLockMerge.Source(LockSourceKind.PLATFORM,
                PnpmLockDocuments.parse(LockfileFixtures.singlePackage("foo", "1.0.0", "sha512-pin")));
        var agent = new PnpmLockMerge.Source(LockSourceKind.AGENT_VERSION, PnpmLockDocuments.parse(
                LockfileFixtures.singlePackageWithPeer("foo", "2.0.0", "2.0.0(peer@2.0.0)", "sha512-other")));
        var deps = PnpmLockMerge.merge(List.of(platform, agent)).document().at("/importers/./dependencies");
        assertThat(deps.path("foo__2.0.0").get("version").textValue()).isEqualTo("foo@2.0.0(peer@2.0.0)");
        var explicit = new PnpmLockMerge.Source(LockSourceKind.AGENT_VERSION,
                PnpmLockDocuments.parse(LockfileFixtures.singlePackage("foo__2.0.0", "1.0.0", "sha512-explicit")));
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(() -> PnpmLockMerge.merge(List.of(platform, agent, explicit)))
                .extracting(LockfileException::kind).isEqualTo(LockfileException.Kind.PACKAGE_CONFLICT);
    }

    /**
     * 同 exact pin、不同 peer 后缀必须 PACKAGE_CONFLICT，不能静默盖掉
     */
    @Test
    void rejectsSamePinWithDifferentPeerSuffix() {
        var react18 = PnpmLockDocuments.parse(LockfileFixtures.singlePackageWithPeer(
                "foo", "1.0.0", "1.0.0(react@18.2.0)", "sha512-react18"));
        var react19 = PnpmLockDocuments.parse(LockfileFixtures.singlePackageWithPeer(
                "foo", "1.0.0", "1.0.0(react@18.3.0)", "sha512-react19"));
        List<PnpmLockMerge.Source> conflict = List.of(
                new PnpmLockMerge.Source(LockSourceKind.PLATFORM, react18),
                new PnpmLockMerge.Source(LockSourceKind.AGENT_VERSION, react19));
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(() -> PnpmLockMerge.merge(conflict))
                .extracting(LockfileException::kind)
                .isEqualTo(LockfileException.Kind.PACKAGE_CONFLICT);
    }

    @Test
    void rejectsSameKeyWithDifferentIntegrity() {
        var left = PnpmLockDocuments.parse(LockfileFixtures.singlePackage("foo", "1.0.0", "sha512-left"));
        var right = PnpmLockDocuments.parse(LockfileFixtures.singlePackage("foo", "1.0.0", "sha512-right"));
        List<PnpmLockMerge.Source> conflict = List.of(
                new PnpmLockMerge.Source(LockSourceKind.PLATFORM, left),
                new PnpmLockMerge.Source(LockSourceKind.AGENT_VERSION, right));
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(() -> PnpmLockMerge.merge(conflict))
                .extracting(LockfileException::kind)
                .isEqualTo(LockfileException.Kind.PACKAGE_CONFLICT);
    }

    @Test
    void rejectsEmptySourcesAndBrokenImporterShape() {
        List<PnpmLockMerge.Source> emptySources = List.of();
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(() -> PnpmLockMerge.merge(emptySources))
                .extracting(LockfileException::kind)
                .isEqualTo(LockfileException.Kind.INVALID_REQUEST);
        List<LockContribution> emptyContributions = List.of();
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(() -> PnpmLockMerge.mergeContributions(emptyContributions))
                .extracting(LockfileException::kind)
                .isEqualTo(LockfileException.Kind.INVALID_REQUEST);
        var valid = PnpmLockDocuments.parse(LockfileFixtures.singlePackage("foo", "1.0.0", "sha512-a"));
        List<PnpmLockMerge.Source> missing = List.of(new PnpmLockMerge.Source(null, valid));
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(() -> PnpmLockMerge.merge(missing))
                .extracting(LockfileException::kind)
                .isEqualTo(LockfileException.Kind.INVALID_REQUEST);
        var broken = PnpmLockDocuments.parse(LockfileFixtures.singlePackage("foo", "1.0.0", "sha512-a"));
        ((com.fasterxml.jackson.databind.node.ObjectNode) broken.path("importers"))
                .set(".", com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode());
        List<PnpmLockMerge.Source> invalidImporter = List.of(
                new PnpmLockMerge.Source(LockSourceKind.PLATFORM, broken));
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(() -> PnpmLockMerge.merge(invalidImporter))
                .extracting(LockfileException::kind)
                .isEqualTo(LockfileException.Kind.INVALID_REQUEST);
        var missingVersion = PnpmLockDocuments.parse(LockfileFixtures.singlePackage("foo", "1.0.0", "sha512-a"));
        ((com.fasterxml.jackson.databind.node.ObjectNode) missingVersion
                .path("importers").path(".").path("dependencies").path("foo")).remove("version");
        List<PnpmLockMerge.Source> noVersion = List.of(
                new PnpmLockMerge.Source(LockSourceKind.PLATFORM, missingVersion));
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(() -> PnpmLockMerge.merge(noVersion))
                .extracting(LockfileException::kind)
                .isEqualTo(LockfileException.Kind.INVALID_REQUEST);
        var sectionNotObject = PnpmLockDocuments.parse(LockfileFixtures.singlePackage("foo", "1.0.0", "sha512-a"));
        ((com.fasterxml.jackson.databind.node.ObjectNode) sectionNotObject.path("importers").path("."))
                .set("optionalDependencies", com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode());
        List<PnpmLockMerge.Source> badSection = List.of(
                new PnpmLockMerge.Source(LockSourceKind.PLATFORM, sectionNotObject));
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(() -> PnpmLockMerge.merge(badSection))
                .extracting(LockfileException::kind)
                .isEqualTo(LockfileException.Kind.INVALID_REQUEST);
    }

    @Test
    void prefersPlatformSettings() {
        var platform = PnpmLockDocuments.parse("""
                lockfileVersion: '9.0'
                settings:
                  autoInstallPeers: false
                importers:
                  .:
                    dependencies:
                      foo:
                        specifier: 1.0.0
                        version: 1.0.0
                packages:
                  foo@1.0.0:
                    resolution:
                      integrity: sha512-a
                snapshots:
                  foo@1.0.0: {}
                """);
        var agent = PnpmLockDocuments.parse(LockfileFixtures.singlePackage("bar", "3.0.0", "sha512-b"));
        PnpmLockMerge.Result merged = PnpmLockMerge.merge(List.of(
                new PnpmLockMerge.Source(LockSourceKind.AGENT_VERSION, agent),
                new PnpmLockMerge.Source(LockSourceKind.PLATFORM, platform)));
        assertThat(merged.document().path("settings").path("autoInstallPeers").asBoolean()).isFalse();
        assertThat(merged.document().path("packages").size()).isEqualTo(2);
    }
}
