package io.ecochain.weaver.platform.domain.model;

/**
 * Runtime 池级冷热态（Deployment 副本额语义）
 */
public enum RuntimePoolState {
    /** HPA/副本处于温池 */
    WARM,
    /** 正在压 HPA 并 scale→0 */
    DRAIN,
    /** 副本为 0；storage 仍在 */
    COLD;

    /**
     * 解析库内小写状态码
     *
     * @param value 库字段；不可空
     * @return 对应枚举
     */
    public static RuntimePoolState fromStorage(String value) {
        return RuntimePoolState.valueOf(value.trim().toUpperCase());
    }

    /**
     * 写入库的小写状态码
     *
     * @return 小写名
     */
    public String toStorage() {
        return name().toLowerCase();
    }
}
