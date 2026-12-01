package io.ecochain.weaver.platform.domain.repository;

import java.time.Duration;
import java.time.Instant;

/**
 * 控制面单写者租约（对齐 turn-lease：owner + expires_at + 心跳续租）
 */
public interface ControlPlaneLeaseRepository {

    /**
     * 尝试抢占或续租一把全局租约
     *
     * @param leaseKey 租约键；不可空，例如 {@code weaver:q4:pool-reclaim}
     * @param owner 本实例身份；不可空
     * @param ttl 租约存活时长；必须为正
     * @param now 当前时刻；不可空
     * @return true 表示本实例现为 holder
     */
    boolean tryAcquire(String leaseKey, String owner, Duration ttl, Instant now);

    /**
     * 心跳续租；仅当 owner 仍持有时成功
     *
     * @param leaseKey 租约键；不可空
     * @param owner 本实例身份；不可空
     * @param ttl 续租时长；必须为正
     * @param now 当前时刻；不可空
     * @return true 表示续租成功
     */
    boolean heartbeat(String leaseKey, String owner, Duration ttl, Instant now);
}
