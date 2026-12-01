package io.ecochain.weaver.platform.domain.repository;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Runtime 准入回执平台投影（Intent R1：PG 权威 + 平台可读）
 */
public interface RuntimeHostAdmissionReceiptRepository {
    /**
     * 读取平台登记的回执 JSON
     *
     * @param runtimeId Runtime；不可空
     * @param deploymentRevisionId 修订；不可空
     * @return 回执 canonical JSON；缺省 empty
     */
    Optional<String> find(UUID runtimeId, UUID deploymentRevisionId);

    /**
     * 幂等登记回执；同 revision 重复写入以首次为准（避免副本重放覆盖）
     *
     * @param runtimeId Runtime；不可空
     * @param deploymentRevisionId 修订；不可空
     * @param receiptCanonical 回执 JSON；不可空
     * @param admittedAt 回执内 admittedAt；不可空
     * @param now 写入时钟；不可空
     * @return 平台权威回执 JSON
     */
    String upsertCanonical(UUID runtimeId, UUID deploymentRevisionId, String receiptCanonical,
                           Instant admittedAt, Instant now);
}
