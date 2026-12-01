package io.ecochain.weaver.platform.application.pool;

import io.ecochain.weaver.platform.domain.model.ConversationReclaimState;
import io.ecochain.weaver.platform.domain.model.RuntimePoolState;
import io.ecochain.weaver.platform.domain.repository.ConversationPoolStateRepository;
import io.ecochain.weaver.platform.domain.repository.ControlPlaneLeaseRepository;
import io.ecochain.weaver.platform.domain.repository.RuntimePoolWorkloadRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PoolReclaimServiceTest {
    private static final Instant NOW = Instant.parse("2026-10-31T00:00:00Z");
    private static final UUID RUNTIME = UUID.fromString("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee");

    private ControlPlaneLeaseRepository leases;
    private RuntimePoolWorkloadRepository workloads;
    private ConversationPoolStateRepository conversationStates;
    private KubernetesWorkloadClient kubernetes;
    private PoolReclaimService service;

    @BeforeEach
    void setUp() {
        leases = mock(ControlPlaneLeaseRepository.class);
        workloads = mock(RuntimePoolWorkloadRepository.class);
        conversationStates = mock(ConversationPoolStateRepository.class);
        kubernetes = mock(KubernetesWorkloadClient.class);
        service = new PoolReclaimService(leases, workloads, conversationStates, kubernetes,
                Clock.fixed(NOW, ZoneOffset.UTC), Duration.ofSeconds(30), Duration.ofSeconds(5), 6);
        when(leases.heartbeat(any(), any(), any(), any())).thenReturn(true);
        when(leases.tryAcquire(any(), any(), any(), any())).thenReturn(true);
    }

    @Test
    void nonLeaderSkipsScan() {
        when(leases.tryAcquire(eq(PoolReclaimService.LEASE_KEY), any(), any(), eq(NOW))).thenReturn(false);

        assertThat(service.scanAndReclaim()).isZero();
        verify(workloads, never()).listAll();
    }

    @Test
    void liveNonTerminalRunsBlockDrainWithoutTouchingPdbOrHpa() {
        // I6 / Q4-TC-09：QUEUED/DISPATCHING/RUNNING 等非终态由 hasLiveRuns 门闩挡住 drain
        when(workloads.listAll()).thenReturn(List.of(workload(RuntimePoolState.WARM)));
        when(workloads.hasLiveRuns(RUNTIME)).thenReturn(true);

        assertThat(service.scanAndReclaim()).isZero();
        assertThat(service.eligibleForReclaim(workload(RuntimePoolState.WARM), NOW)).isFalse();
        verify(conversationStates, never()).hasConversationInsideIdleWindow(any(), anyInt(), any());
        verify(kubernetes, never()).drainPdb(any(), any());
        verify(kubernetes, never()).drainHpa(any(), any(), anyInt());
        verify(kubernetes, never()).scaleDeployment(any(), any(), anyInt());
    }

    @Test
    void idleWarmPoolIsDrainedToZeroWithPdbThenHpa() {
        when(workloads.listAll()).thenReturn(List.of(workload(RuntimePoolState.WARM)));
        when(workloads.hasLiveRuns(RUNTIME)).thenReturn(false);
        when(conversationStates.hasConversationInsideIdleWindow(RUNTIME, 1800, NOW)).thenReturn(false);
        when(kubernetes.drainPdb("weaver", "pi-durable-host"))
                .thenReturn(KubernetesWorkloadClient.PdbDrainResult.DELETED);
        when(kubernetes.drainHpa("weaver", "pi-durable-host", 0))
                .thenReturn(KubernetesWorkloadClient.HpaDrainResult.PATCHED);
        when(kubernetes.waitReady(eq("weaver"), eq("pi-durable-host"), eq(0), anyLong())).thenReturn(true);

        assertThat(service.scanAndReclaim()).isEqualTo(1);

        verify(kubernetes).drainPdb("weaver", "pi-durable-host");
        verify(kubernetes).drainHpa("weaver", "pi-durable-host", 0);
        verify(kubernetes).scaleDeployment("weaver", "pi-durable-host", 0);
        verify(workloads).updatePoolState(RUNTIME, RuntimePoolState.COLD, NOW);
        verify(conversationStates).markRuntimeConversations(RUNTIME, ConversationReclaimState.COLD, NOW);
        verify(conversationStates).clearStickyForRuntime(RUNTIME, NOW);
    }

    @Test
    void drainWaitReadyTimeoutLeavesDrainAndDoesNotMarkCold() {
        // B3：scale→0 超时不得标 COLD（短 ready-timeout，避免 mock 瞬返空转）
        PoolReclaimService tight = new PoolReclaimService(leases, workloads, conversationStates, kubernetes,
                Clock.fixed(NOW, ZoneOffset.UTC), Duration.ofSeconds(30), Duration.ofMillis(80), 6);
        RuntimePoolWorkloadRepository.Workload pool = workload(RuntimePoolState.WARM);
        when(kubernetes.drainPdb(any(), any())).thenReturn(KubernetesWorkloadClient.PdbDrainResult.DELETED);
        when(kubernetes.drainHpa(any(), any(), anyInt()))
                .thenReturn(KubernetesWorkloadClient.HpaDrainResult.PATCHED);
        when(kubernetes.waitReady(eq("weaver"), eq("pi-durable-host"), eq(0), anyLong())).thenReturn(false);

        assertThatThrownBy(() -> tight.reclaimPool(pool, NOW))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("pool drain timed out");

        verify(workloads).updatePoolState(RUNTIME, RuntimePoolState.DRAIN, NOW);
        verify(workloads, never()).updatePoolState(RUNTIME, RuntimePoolState.COLD, NOW);
        verify(conversationStates, never())
                .markRuntimeConversations(RUNTIME, ConversationReclaimState.COLD, NOW);
        verify(conversationStates, never()).clearStickyForRuntime(any(), any());
    }

    @Test
    void waitReadyHoldingLeaseHeartbeatsDuringSlices() {
        // B2：分片等待时续租，避免 lease TTL ≪ ready-timeout 时双 leader
        AtomicInteger slices = new AtomicInteger();
        when(kubernetes.waitReady(eq("weaver"), eq("pi-durable-host"), eq(0), anyLong())).thenAnswer(invocation -> {
            slices.incrementAndGet();
            return slices.get() >= 2;
        });

        assertThat(service.waitReadyHoldingLease("weaver", "pi-durable-host", 0)).isTrue();
        verify(leases, atLeastOnce()).heartbeat(eq(PoolReclaimService.LEASE_KEY), any(), any(), any());
        assertThat(slices.get()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void lostLeaseDuringWaitAbortsWithoutMarkingCold() {
        when(leases.heartbeat(any(), any(), any(), any())).thenReturn(false);
        when(leases.tryAcquire(any(), any(), any(), any())).thenReturn(false);
        RuntimePoolWorkloadRepository.Workload pool = workload(RuntimePoolState.WARM);
        when(kubernetes.drainPdb(any(), any())).thenReturn(KubernetesWorkloadClient.PdbDrainResult.MISSING);
        when(kubernetes.drainHpa(any(), any(), anyInt()))
                .thenReturn(KubernetesWorkloadClient.HpaDrainResult.PATCHED);

        assertThatThrownBy(() -> service.reclaimPool(pool, NOW))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("lost pool-reclaim leader lease");

        verify(workloads, never()).updatePoolState(RUNTIME, RuntimePoolState.COLD, NOW);
    }

    @Test
    void ensureWarmScalesColdPoolAndClearsStickyThenResumesPdb() {
        when(workloads.findByRuntimeId(RUNTIME)).thenReturn(Optional.of(workload(RuntimePoolState.COLD)));
        when(conversationStates.getOrDefault(any())).thenReturn(
                new ConversationPoolStateRepository.Snapshot(
                        UUID.randomUUID(), ConversationReclaimState.COLD, null, null, null, null, NOW));
        when(kubernetes.waitReady(eq("weaver"), eq("pi-durable-host"), eq(2), anyLong())).thenReturn(true);

        UUID conversationId = UUID.randomUUID();
        service.ensureWarmForConversation(RUNTIME, conversationId);

        verify(conversationStates).clearStickyForRuntime(RUNTIME, NOW);
        verify(kubernetes).scaleDeployment("weaver", "pi-durable-host", 2);
        verify(kubernetes).resumeHpa("weaver", "pi-durable-host", "pi-durable-host", 2, 6);
        verify(kubernetes).resumePdb("weaver", "pi-durable-host", "pi-durable-host", 1);
        verify(conversationStates).clearSticky(conversationId, NOW);
        verify(conversationStates).setReclaimState(conversationId, ConversationReclaimState.HOT, NOW);
    }

    @Test
    void ensureWarmSkipsWhenAlreadyWarmAndHot() {
        UUID conversationId = UUID.randomUUID();
        when(workloads.findByRuntimeId(RUNTIME)).thenReturn(Optional.of(workload(RuntimePoolState.WARM)));
        when(conversationStates.getOrDefault(conversationId)).thenReturn(
                new ConversationPoolStateRepository.Snapshot(
                        conversationId, ConversationReclaimState.HOT, null, null, null, null, NOW));

        service.ensureWarmForConversation(RUNTIME, conversationId);

        verify(kubernetes, never()).scaleDeployment(any(), any(), anyInt());
        verify(conversationStates, never()).setReclaimState(any(), any(), any());
    }

    @Test
    void ensureWarmNoopsWhenWorkloadMissing() {
        when(workloads.findByRuntimeId(RUNTIME)).thenReturn(Optional.empty());

        service.ensureWarmForConversation(RUNTIME, UUID.randomUUID());

        verify(leases, never()).tryAcquire(any(), any(), any(), any());
    }

    @Test
    void ensureWarmWaitsForPeerLeaderWhenLeaseBusy() {
        UUID conversationId = UUID.randomUUID();
        when(workloads.findByRuntimeId(RUNTIME))
                .thenReturn(Optional.of(workload(RuntimePoolState.COLD)))
                .thenReturn(Optional.of(workload(RuntimePoolState.WARM)));
        when(conversationStates.getOrDefault(conversationId)).thenReturn(
                new ConversationPoolStateRepository.Snapshot(
                        conversationId, ConversationReclaimState.COLD, null, null, null, null, NOW));
        when(leases.tryAcquire(eq(PoolReclaimService.LEASE_KEY), any(), any(), eq(NOW))).thenReturn(false);

        service.ensureWarmForConversation(RUNTIME, conversationId);

        verify(kubernetes, never()).scaleDeployment(any(), any(), anyInt());
        verify(conversationStates).clearSticky(conversationId, NOW);
        verify(conversationStates).setReclaimState(conversationId, ConversationReclaimState.HOT, NOW);
    }

    @Test
    void ensureWarmTimesOutWaitingForPeerLeader() {
        UUID conversationId = UUID.randomUUID();
        PoolReclaimService tight = new PoolReclaimService(leases, workloads, conversationStates, kubernetes,
                Clock.fixed(NOW, ZoneOffset.UTC), Duration.ofSeconds(30), Duration.ofMillis(60), 6);
        when(workloads.findByRuntimeId(RUNTIME)).thenReturn(Optional.of(workload(RuntimePoolState.COLD)));
        when(conversationStates.getOrDefault(conversationId)).thenReturn(
                new ConversationPoolStateRepository.Snapshot(
                        conversationId, ConversationReclaimState.COLD, null, null, null, null, NOW));
        when(leases.tryAcquire(eq(PoolReclaimService.LEASE_KEY), any(), any(), eq(NOW))).thenReturn(false);

        assertThatThrownBy(() -> tight.ensureWarmForConversation(RUNTIME, conversationId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("timed out waiting for peer leader");
    }

    @Test
    void scanSkipsNonWarmAndContinuesAfterSinglePoolFailure() {
        RuntimePoolWorkloadRepository.Workload cold = workload(RuntimePoolState.COLD);
        RuntimePoolWorkloadRepository.Workload failing = workload(RuntimePoolState.WARM);
        when(workloads.listAll()).thenReturn(List.of(cold, failing));
        when(workloads.hasLiveRuns(RUNTIME)).thenReturn(false);
        when(conversationStates.hasConversationInsideIdleWindow(eq(RUNTIME), eq(1800), any())).thenReturn(false);
        when(kubernetes.drainPdb(any(), any())).thenReturn(KubernetesWorkloadClient.PdbDrainResult.DELETED);
        when(kubernetes.drainHpa(any(), any(), anyInt()))
                .thenReturn(KubernetesWorkloadClient.HpaDrainResult.PATCHED);
        when(kubernetes.waitReady(eq("weaver"), eq("pi-durable-host"), eq(0), anyLong())).thenReturn(false);

        PoolReclaimService tight = new PoolReclaimService(leases, workloads, conversationStates, kubernetes,
                Clock.fixed(NOW, ZoneOffset.UTC), Duration.ofSeconds(30), Duration.ofMillis(40), 6);

        assertThat(tight.scanAndReclaim()).isZero();
        verify(workloads, never()).updatePoolState(RUNTIME, RuntimePoolState.COLD, NOW);
    }

    @Test
    void wakePoolTimeoutLeavesDrain() {
        PoolReclaimService tight = new PoolReclaimService(leases, workloads, conversationStates, kubernetes,
                Clock.fixed(NOW, ZoneOffset.UTC), Duration.ofSeconds(30), Duration.ofMillis(40), 6);
        when(kubernetes.waitReady(eq("weaver"), eq("pi-durable-host"), eq(2), anyLong())).thenReturn(false);
        RuntimePoolWorkloadRepository.Workload cold = workload(RuntimePoolState.COLD);

        assertThatThrownBy(() -> tight.wakePool(cold, NOW))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("pool wake timed out");
        verify(workloads, never()).updatePoolState(RUNTIME, RuntimePoolState.WARM, NOW);
        verify(kubernetes, never()).resumePdb(any(), any(), any(), anyInt());
    }

    private static RuntimePoolWorkloadRepository.Workload workload(RuntimePoolState state) {
        return new RuntimePoolWorkloadRepository.Workload(
                RUNTIME, "weaver", "pi-durable-host", "pi-durable-host", 2, state, 1800, NOW);
    }
}
