package io.ecochain.weaver.platform.domain.model;

import java.util.Objects;
import java.util.Optional;

/**
 * 构建/滚动失败码；本刀只处理 BUILD_FAILED / PUSH_FAILED 回传
 */
public enum LockFailureCode {
    BUILD_FAILED("BUILD_FAILED"),
    PUSH_FAILED("PUSH_FAILED"),
    ROLL_TIMEOUT("ROLL_TIMEOUT"),
    DRAIN_TIMEOUT("DRAIN_TIMEOUT");

    private final String wire;

    LockFailureCode(String wire) {
        this.wire = wire;
    }

    /**
     * @return HTTP/DB 取值
     */
    public String wire() {
        return wire;
    }

    /**
     * builder 回传允许的失败码，不含滚动超时
     *
     * @param value 请求 failureCode；可空
     * @return BUILD_FAILED 或 PUSH_FAILED；其它 empty
     */
    public static Optional<LockFailureCode> fromBuilderWire(String value) {
        if (Objects.equals(BUILD_FAILED.wire, value) || Objects.equals(PUSH_FAILED.wire, value)) {
            return fromWire(value);
        }
        return Optional.empty();
    }

    /**
     * @param value 库中的失败码；可空
     * @return 枚举；无法识别则为 empty
     */
    public static Optional<LockFailureCode> fromWire(String value) {
        for (LockFailureCode code : values()) {
            if (Objects.equals(code.wire, value)) {
                return Optional.of(code);
            }
        }
        return Optional.empty();
    }
}
