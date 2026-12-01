package io.ecochain.weaver.platform.application.lockfile;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/**
 * T8 exact pin：范围依赖不得进入状态集合
 */
class PnpmLockPinValidatorTest {
    @ParameterizedTest
    @ValueSource(strings = {"1.0.0", "1.2.3-beta.1", "0.0.1", "npm:foo@1.2.3", "npm:@scope/foo@1.0.0"})
    void acceptsExactPins(String specifier) {
        assertThat(PnpmLockPinValidator.isExactPin(specifier)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"^1.0.0", "~1.0.0", "*", "latest", ">=1.0.0", "1.0.0 || 2.0.0", "1.0.0 - 2.0.0",
            "workspace:*", "catalog:foo"})
    void rejectsRangesAndProtocols(String specifier) {
        assertThat(PnpmLockPinValidator.isExactPin(specifier)).isFalse();
        var parsed = PnpmLockDocuments.parse(LockfileFixtures.ranged(specifier));
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(() -> PnpmLockPinValidator.validate(parsed))
                .extracting(LockfileException::kind)
                .isEqualTo(LockfileException.Kind.PIN_REQUIRED);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" 1.0.0", "npm:@", "npm:x"})
    void rejectsNullBlankAliasAndPaddedPins(String specifier) {
        assertThat(PnpmLockPinValidator.isExactPin(specifier)).isFalse();
    }

    @Test
    void validateRejectsMissingImportersAndNonObjectSections() {
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(() -> PnpmLockPinValidator.validate(null))
                .extracting(LockfileException::kind)
                .isEqualTo(LockfileException.Kind.INVALID_REQUEST);
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        root.put("lockfileVersion", "9.0");
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(() -> PnpmLockPinValidator.validate(root))
                .extracting(LockfileException::kind)
                .isEqualTo(LockfileException.Kind.INVALID_REQUEST);
        root.set("importers", JsonNodeFactory.instance.arrayNode());
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(() -> PnpmLockPinValidator.validate(root))
                .extracting(LockfileException::kind)
                .isEqualTo(LockfileException.Kind.INVALID_REQUEST);
        ObjectNode importers = JsonNodeFactory.instance.objectNode();
        importers.set(".", JsonNodeFactory.instance.arrayNode());
        root.set("importers", importers);
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(() -> PnpmLockPinValidator.validate(root))
                .extracting(LockfileException::kind)
                .isEqualTo(LockfileException.Kind.INVALID_REQUEST);
        ObjectNode importer = JsonNodeFactory.instance.objectNode();
        importer.set("dependencies", JsonNodeFactory.instance.arrayNode());
        importers.set(".", importer);
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(() -> PnpmLockPinValidator.validate(root))
                .extracting(LockfileException::kind)
                .isEqualTo(LockfileException.Kind.INVALID_REQUEST);
        ObjectNode deps = JsonNodeFactory.instance.objectNode();
        deps.set("foo", JsonNodeFactory.instance.arrayNode());
        importer.set("dependencies", deps);
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(() -> PnpmLockPinValidator.validate(root))
                .extracting(LockfileException::kind)
                .isEqualTo(LockfileException.Kind.INVALID_REQUEST);
        ObjectNode entry = JsonNodeFactory.instance.objectNode();
        deps.set("foo", entry);
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(() -> PnpmLockPinValidator.validate(root))
                .extracting(LockfileException::kind)
                .isEqualTo(LockfileException.Kind.INVALID_REQUEST);
    }
}
