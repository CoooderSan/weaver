package io.ecochain.weaver.platform.application.lockfile;

/**
 * Lockfile 控制面失败；只暴露稳定 code，不回显 lock 正文、SQL 或构建日志
 */
public final class LockfileException extends RuntimeException {
    /**
     * RFC 9457 错误种类，code 字符串对客户端稳定
     */
    public enum Kind {
        INVALID_REQUEST(400, "lock-invalid-request"),
        PIN_REQUIRED(422, "lock-pin-required"),
        VERSION_IMMUTABLE(409, "lock-version-immutable"),
        PACKAGE_CONFLICT(409, "lock-package-conflict"),
        DIGEST_MISMATCH(409, "lock-digest-mismatch"),
        RETRY_EXHAUSTED(409, "lock-retry-exhausted");

        public final int status;
        public final String code;

        Kind(int status, String code) {
            this.status = status;
            this.code = code;
        }
    }

    private final Kind kind;

    /**
     * @param kind 失败种类；不可空
     */
    public LockfileException(Kind kind) {
        super(kind.code);
        this.kind = kind;
    }

    /**
     * @return 失败种类
     */
    public Kind kind() {
        return kind;
    }
}
