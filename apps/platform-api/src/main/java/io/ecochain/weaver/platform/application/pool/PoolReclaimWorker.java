package io.ecochain.weaver.platform.application.pool;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Q4 池回收定时扫描；默认关闭，需显式启用
 */
@Component
@ConditionalOnProperty(name = "weaver.platform.pool.reclaim.enabled", havingValue = "true")
public class PoolReclaimWorker {
    private final PoolReclaimService reclaim;

    /**
     * @param reclaim 协调器；不可空
     */
    public PoolReclaimWorker(PoolReclaimService reclaim) {
        this.reclaim = reclaim;
    }

    /**
     * 固定延迟扫描 idle 池
     */
    @Scheduled(fixedDelayString = "${weaver.platform.pool.reclaim.fixed-delay:15000}")
    public void scheduled() {
        reclaim.scanAndReclaim();
    }
}
