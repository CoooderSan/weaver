package io.ecochain.weaver.platform.application.pool;

import org.junit.jupiter.api.Test;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 定时扫描 worker 委托协调器
 */
class PoolReclaimWorkerTest {
    @Test
    void scheduledDelegatesToScanAndReclaim() {
        PoolReclaimService reclaim = mock(PoolReclaimService.class);
        when(reclaim.scanAndReclaim()).thenReturn(2);

        new PoolReclaimWorker(reclaim).scheduled();

        verify(reclaim).scanAndReclaim();
    }
}
