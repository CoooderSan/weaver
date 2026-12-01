package io.ecochain.weaver.platform.application.lockfile;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.ecochain.weaver.platform.domain.model.LockBuildStatus;
import io.ecochain.weaver.platform.domain.model.LockEventType;
import io.ecochain.weaver.platform.domain.model.LockFailureCode;
import io.ecochain.weaver.platform.domain.model.LockQueueStatus;
import io.ecochain.weaver.platform.domain.model.LockSourceKind;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/**
 * 线格式与 digest 非法输入：未知枚举返回 empty，digest 拒绝非对象字段
 */
class LockfileWireCodecTest {
    @Test
    void enumsRejectUnknownAndNullWireValues() {
        assertThat(LockEventType.fromWire(null)).isEmpty();
        assertThat(LockEventType.fromWire("lock.other")).isEmpty();
        assertThat(LockBuildStatus.fromWire(null)).isEmpty();
        assertThat(LockBuildStatus.fromWire("building")).isEmpty();
        assertThat(LockQueueStatus.fromWire(null)).isEmpty();
        assertThat(LockQueueStatus.fromWire("unknown")).isEmpty();
        assertThat(LockSourceKind.fromWire(null)).isEmpty();
        assertThat(LockSourceKind.fromWire("git")).isEmpty();
        assertThat(LockFailureCode.fromWire("NOPE")).isEmpty();
        assertThat(LockFailureCode.fromBuilderWire("ROLL_TIMEOUT")).isEmpty();
        assertThat(LockFailureCode.fromBuilderWire("BUILD_FAILED")).contains(LockFailureCode.BUILD_FAILED);
    }

    @Test
    void digestRejectsNullAndNonObjectSections() {
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(() -> LockDigest.of(null))
                .extracting(LockfileException::kind)
                .isEqualTo(LockfileException.Kind.INVALID_REQUEST);
        var notObject = JsonNodeFactory.instance.textNode("nope");
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(() -> LockDigest.of(notObject))
                .extracting(LockfileException::kind)
                .isEqualTo(LockfileException.Kind.INVALID_REQUEST);
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        root.put("lockfileVersion", "9.0");
        root.set("packages", JsonNodeFactory.instance.arrayNode());
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(() -> LockDigest.of(root))
                .extracting(LockfileException::kind)
                .isEqualTo(LockfileException.Kind.INVALID_REQUEST);
        ObjectNode missing = JsonNodeFactory.instance.objectNode();
        missing.put("lockfileVersion", "9.0");
        assertThat(LockDigest.of(missing)).startsWith("sha256:");
    }
}
