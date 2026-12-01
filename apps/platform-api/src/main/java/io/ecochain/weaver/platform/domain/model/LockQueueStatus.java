package io.ecochain.weaver.platform.domain.model;

import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * 当前 lock 状态机：注册后 pending，构建成功 ready，失败 failed
 */
public enum LockQueueStatus {
    PENDING("pending"),
    BUILDING("building"),
    READY("ready"),
    FAILED("failed");

    private final String wire;

    LockQueueStatus(String wire) {
        this.wire = wire;
    }

    /**
     * @return HTTP/DB 取值
     */
    public String wire() {
        return wire;
    }

    /**
     * @param value 库中的 status；可空
     * @return 枚举；无法识别则为 empty
     */
    public static Optional<LockQueueStatus> fromWire(String value) {
        if (value == null) {
            return Optional.empty();
        }
        String normalized = value.toLowerCase(Locale.ROOT);
        for (LockQueueStatus status : values()) {
            if (Objects.equals(status.wire, normalized)) {
                return Optional.of(status);
            }
        }
        return Optional.empty();
    }
}
