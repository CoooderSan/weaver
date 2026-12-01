package io.ecochain.weaver.platform.domain.model;

import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * builder 回传的构建结果；成功才由 Weaver 发号
 */
public enum LockBuildStatus {
    READY("ready"),
    FAILED("failed");

    private final String wire;

    LockBuildStatus(String wire) {
        this.wire = wire;
    }

    /**
     * @return HTTP 取值
     */
    public String wire() {
        return wire;
    }

    /**
     * @param value 请求 buildStatus；可空
     * @return 枚举；无法识别则为 empty
     */
    public static Optional<LockBuildStatus> fromWire(String value) {
        if (value == null) {
            return Optional.empty();
        }
        String normalized = value.toLowerCase(Locale.ROOT);
        for (LockBuildStatus status : values()) {
            if (Objects.equals(status.wire, normalized)) {
                return Optional.of(status);
            }
        }
        return Optional.empty();
    }
}
