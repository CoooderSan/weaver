package io.ecochain.weaver.platform.domain.model;

/**
 * 会话在池冷热语义下的回收态
 *
 * <p>与 {@link ConversationStatus} 正交：cold 仍保留 storage，且不是 CLOSED。</p>
 */
public enum ConversationReclaimState {
    /** 池热，可直接派 turn */
    HOT,
    /** leader 正在 drain / scale */
    RECLAIMING,
    /** 池已收或会话超 TTL 且池规则满足；再调需先拉起 */
    COLD;

    /**
     * 解析库内小写状态码
     *
     * @param value 库字段；不可空
     * @return 对应枚举
     */
    public static ConversationReclaimState fromStorage(String value) {
        return ConversationReclaimState.valueOf(value.trim().toUpperCase());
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
