package io.ecochain.weaver.platform.domain.model;

import java.util.Objects;
import java.util.Optional;

/**
 * 给 operator 拉的 lock 事件；禁止写入 outbox_event
 */
public enum LockEventType {
    CHANGED("lock.changed"),
    UPDATED("lock.updated");

    private final String wire;

    LockEventType(String wire) {
        this.wire = wire;
    }

    /**
     * @return 事件名
     */
    public String wire() {
        return wire;
    }

    /**
     * @param value 库中的 event_type；可空
     * @return 枚举；无法识别则为 empty
     */
    public static Optional<LockEventType> fromWire(String value) {
        for (LockEventType type : values()) {
            if (Objects.equals(type.wire, value)) {
                return Optional.of(type);
            }
        }
        return Optional.empty();
    }
}
