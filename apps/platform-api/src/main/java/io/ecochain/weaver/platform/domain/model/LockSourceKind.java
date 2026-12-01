package io.ecochain.weaver.platform.domain.model;

import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * lock 贡献来源：平台根 lock 或某个 Agent Version 声明的依赖闭包
 */
public enum LockSourceKind {
    PLATFORM("platform"),
    AGENT_VERSION("agent-version");

    private final String wire;

    LockSourceKind(String wire) {
        this.wire = wire;
    }

    /**
     * @return HTTP/DB 使用的稳定小写取值
     */
    public String wire() {
        return wire;
    }

    /**
     * 解析贡献来源；无法识别时返回 empty 由调用方转成 invalid-request
     *
     * @param value 请求或库中的来源字符串；可空
     * @return 枚举；无法识别则为 empty
     */
    public static Optional<LockSourceKind> fromWire(String value) {
        if (value == null) {
            return Optional.empty();
        }
        String normalized = value.toLowerCase(Locale.ROOT);
        for (LockSourceKind kind : values()) {
            if (Objects.equals(kind.wire, normalized)) {
                return java.util.Optional.of(kind);
            }
        }
        return java.util.Optional.empty();
    }
}
