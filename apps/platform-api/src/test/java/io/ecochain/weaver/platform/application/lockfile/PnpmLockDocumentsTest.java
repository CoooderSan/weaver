package io.ecochain.weaver.platform.application.lockfile;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/**
 * YAML 解析边界：空/非法/非 v9/settings 非对象，以及 sortKeys 递归
 */
class PnpmLockDocumentsTest {
    @Test
    void parseRejectsNullEmptyArrayAndBrokenYaml() {
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(() -> PnpmLockDocuments.parse(null))
                .extracting(LockfileException::kind)
                .isEqualTo(LockfileException.Kind.INVALID_REQUEST);
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(() -> PnpmLockDocuments.parse(""))
                .extracting(LockfileException::kind)
                .isEqualTo(LockfileException.Kind.INVALID_REQUEST);
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(() -> PnpmLockDocuments.parse("- just-a-list"))
                .extracting(LockfileException::kind)
                .isEqualTo(LockfileException.Kind.INVALID_REQUEST);
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(() -> PnpmLockDocuments.parse("lockfileVersion: ["))
                .extracting(LockfileException::kind)
                .isEqualTo(LockfileException.Kind.INVALID_REQUEST);
    }

    @Test
    void parseRejectsNonV9AndNonObjectSettings() {
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(() -> PnpmLockDocuments.parse("""
                        lockfileVersion: '8.0'
                        importers: {}
                        packages: {}
                        snapshots: {}
                        """))
                .extracting(LockfileException::kind)
                .isEqualTo(LockfileException.Kind.INVALID_REQUEST);
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(() -> PnpmLockDocuments.parse("""
                        lockfileVersion: '9.0'
                        settings: []
                        importers: {}
                        packages: {}
                        snapshots: {}
                        """))
                .extracting(LockfileException::kind)
                .isEqualTo(LockfileException.Kind.INVALID_REQUEST);
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(() -> PnpmLockDocuments.parse("""
                        lockfileVersion: '9.0'
                        importers: []
                        packages: {}
                        snapshots: {}
                        """))
                .extracting(LockfileException::kind)
                .isEqualTo(LockfileException.Kind.INVALID_REQUEST);
    }

    @Test
    void acceptsNumericV9AndSortsArrayChildren() {
        JsonNode parsed = PnpmLockDocuments.parse("""
                lockfileVersion: 9.0
                importers: {}
                packages: {}
                snapshots: {}
                """);
        assertThat(parsed.path("lockfileVersion").decimalValue()).isEqualByComparingTo("9.0");
        ArrayNode array = JsonNodeFactory.instance.arrayNode();
        ObjectNode second = JsonNodeFactory.instance.objectNode();
        second.put("b", 1);
        second.put("a", 2);
        array.add(second);
        array.add("plain");
        JsonNode sorted = PnpmLockDocuments.sortKeys(array);
        assertThat(sorted.get(0).fieldNames().next()).isEqualTo("a");
        assertThat(sorted.get(1).asText()).isEqualTo("plain");
        assertThat(PnpmLockDocuments.sortKeys(null)).isNull();
        ObjectNode scalarHolder = JsonNodeFactory.instance.objectNode();
        scalarHolder.put("n", 1);
        assertThat(PnpmLockDocuments.toYaml(scalarHolder)).contains("1");
    }
}
