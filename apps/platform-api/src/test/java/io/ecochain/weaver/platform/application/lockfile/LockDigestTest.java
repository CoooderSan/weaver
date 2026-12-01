package io.ecochain.weaver.platform.application.lockfile;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * stateDigest 只哈希四字段且与键顺序无关
 */
class LockDigestTest {
    @Test
    void hashesCanonicalFourFieldsIndependentOfKeyOrder() {
        JsonNode first = PnpmLockDocuments.parse(LockfileFixtures.singlePackage("foo", "1.0.0", "sha512-aaaa"));
        String digest = LockDigest.of(first);
        assertThat(digest).matches("sha256:[a-f0-9]{64}");
        ObjectNode shuffled = first.deepCopy();
        shuffled.remove("importers");
        shuffled.set("importers", first.get("importers"));
        assertThat(LockDigest.of(shuffled)).isEqualTo(digest);
        JsonNode other = PnpmLockDocuments.parse(LockfileFixtures.singlePackage("foo", "1.0.1", "sha512-aaaa"));
        assertThat(LockDigest.of(other)).isNotEqualTo(digest);
    }

    @Test
    void ignoresSettingsWhenHashing() {
        var withSettings = PnpmLockDocuments.parse(LockfileFixtures.singlePackage("foo", "1.0.0", "sha512-aaaa"));
        String yaml = LockfileFixtures.singlePackage("foo", "1.0.0", "sha512-aaaa")
                .replace("settings:\n  autoInstallPeers: true\n", "");
        var withoutSettings = PnpmLockDocuments.parse(yaml);
        assertThat(LockDigest.of(withSettings)).isEqualTo(LockDigest.of(withoutSettings));
    }
}
