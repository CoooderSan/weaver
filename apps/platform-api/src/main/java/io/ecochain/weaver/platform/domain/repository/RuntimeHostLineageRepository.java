package io.ecochain.weaver.platform.domain.repository;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Runtime 权威 host lineage 投影（出 emptyDir）
 */
public interface RuntimeHostLineageRepository {

    /**
     * 读取平台登记的 canonical lineage
     *
     * @param runtimeId Runtime；不可空
     * @return lineage；缺省 empty
     */
    Optional<UUID> find(UUID runtimeId);

    /**
     * 首次登记或确认既有 lineage
     *
     * <p>若已存在则返回既有值（平台为准）；否则写入 proposed。</p>
     *
     * @param runtimeId Runtime；不可空
     * @param proposed 宿主提议的 lineage；不可空
     * @param now 更新时刻；不可空
     * @return 平台权威 lineage
     */
    UUID upsertCanonical(UUID runtimeId, UUID proposed, Instant now);
}
