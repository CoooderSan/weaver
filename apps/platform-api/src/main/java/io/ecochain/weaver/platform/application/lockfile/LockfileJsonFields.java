package io.ecochain.weaver.platform.application.lockfile;

/**
 * lockfile JSON 字段名；抽出字面量以满足零新增 violation 门禁
 */
public final class LockfileJsonFields {
    public static final String SOURCE_KIND = "sourceKind";
    public static final String SOURCE_ID = "sourceId";
    public static final String VERSION = "version";
    public static final String LOCKFILE = "lockfile";
    public static final String STATE_DIGEST = "stateDigest";
    public static final String BUILD_STATUS = "buildStatus";
    public static final String IMAGE_REF = "imageRef";
    public static final String FAILURE_CODE = "failureCode";
    public static final String LOCK_VERSION = "lockVersion";
    public static final String EVENT = "event";
    public static final String AT = "at";

    /**
     * 常量持有类，禁止实例化
     */
    private LockfileJsonFields() {
    }
}
