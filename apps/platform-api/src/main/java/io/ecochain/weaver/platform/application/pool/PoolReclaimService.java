package io.ecochain.weaver.platform.application.pool;

import io.ecochain.weaver.platform.domain.model.ConversationReclaimState;
import io.ecochain.weaver.platform.domain.model.RuntimePoolState;
import io.ecochain.weaver.platform.domain.repository.ConversationPoolStateRepository;
import io.ecochain.weaver.platform.domain.repository.ControlPlaneLeaseRepository;
import io.ecochain.weaver.platform.domain.repository.RuntimePoolWorkloadRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Q4 池级 idle TTL 回收与再拉起协调器（仅 leader 执行写路径）
 *
 * <p>I7：drain/wake 等待期间按 lease TTL/2 心跳续租；丢租后停止写池态，避免双 leader 双缩。</p>
 * <p>PDB-AUTO：drain 前删 PDB，wake 后恢复；冷池清 sticky，避免冷续首 turn 打旧 Pod IP。</p>
 */
@Service
public class PoolReclaimService {
    public static final String LEASE_KEY = "weaver:q4:pool-reclaim";
    private static final Logger LOG = LoggerFactory.getLogger(PoolReclaimService.class);

    private final ControlPlaneLeaseRepository leases;
    private final RuntimePoolWorkloadRepository workloads;
    private final ConversationPoolStateRepository conversationStates;
    private final KubernetesWorkloadClient kubernetes;
    private final Clock clock;
    private final String owner;
    private final Duration leaseTtl;
    private final long readyTimeoutMs;
    private final long leaseHeartbeatMs;
    private final int maxReplicas;

    /**
     * @param leases 租约仓储；不可空
     * @param workloads 工作负载绑定；不可空
     * @param conversationStates 会话旁表；不可空
     * @param kubernetes K8s 客户端；不可空
     * @param clock 时钟；不可空
     * @param leaseTtl leader 租约 TTL（等待中按 TTL/2 续租）
     * @param readyTimeout 拉起/收光等待预算
     * @param maxReplicas 恢复 HPA 时的 max（demo 默认 6）
     */
    public PoolReclaimService(ControlPlaneLeaseRepository leases,
                              RuntimePoolWorkloadRepository workloads,
                              ConversationPoolStateRepository conversationStates,
                              KubernetesWorkloadClient kubernetes,
                              Clock clock,
                              @Value("${weaver.platform.pool.reclaim.lease-ttl:PT30S}") Duration leaseTtl,
                              @Value("${weaver.platform.pool.reclaim.ready-timeout:PT120S}") Duration readyTimeout,
                              @Value("${weaver.platform.pool.reclaim.hpa-max-replicas:6}") int maxReplicas) {
        this.leases = leases;
        this.workloads = workloads;
        this.conversationStates = conversationStates;
        this.kubernetes = kubernetes;
        this.clock = clock;
        this.owner = "pool-reclaim-" + UUID.randomUUID();
        this.leaseTtl = leaseTtl;
        this.readyTimeoutMs = readyTimeout.toMillis();
        // 续租间隔取 TTL/2，且至少 1s，保证 ready-timeout≫lease-ttl 时仍能覆盖等待
        this.leaseHeartbeatMs = Math.max(1_000L, leaseTtl.toMillis() / 2);
        this.maxReplicas = maxReplicas;
    }

    /**
     * leader 扫描：整池 idle 则 drain→scale0→cold
     *
     * @return 本轮成功收光的 runtime 数
     */
    public int scanAndReclaim() {
        Instant now = Instant.now(clock);
        if (!leases.tryAcquire(LEASE_KEY, owner, leaseTtl, now)) {
            return 0;
        }
        int touched = 0;
        for (RuntimePoolWorkloadRepository.Workload workload : workloads.listAll()) {
            if (!eligibleForReclaim(workload, now)) {
                continue;
            }
            try {
                reclaimPool(workload, Instant.now(clock));
                touched++;
            } catch (RuntimeException failure) {
                // 单池失败不中断扫描；失败路径保持 DRAIN，勿伪造成 COLD
                LOG.error("pool reclaim aborted runtime={}", workload.runtimeId(), failure);
            }
        }
        renewLeaseOrThrow();
        return touched;
    }

    /**
     * 是否满足整池 idle 收光条件（温池、无在飞、各会话生效 TTL 窗外无热会话）
     *
     * @param workload 绑定；不可空
     * @param now 扫描时刻；不可空
     * @return true 表示可 drain
     */
    boolean eligibleForReclaim(RuntimePoolWorkloadRepository.Workload workload, Instant now) {
        if (workload.poolState() != RuntimePoolState.WARM) {
            return false;
        }
        // I6 / Q4-TC-09：有 live/非终态 Run 不进 drain
        if (workloads.hasLiveRuns(workload.runtimeId())) {
            return false;
        }
        // TC-01：会话 invoke TTL 覆盖优先于 workload.idle_ttl_seconds
        return !conversationStates.hasConversationInsideIdleWindow(
                workload.runtimeId(), workload.idleTtlSeconds(), now);
    }

    /**
     * 再调 conversation 前：若池 cold / 会话 cold，则 scale→N 并恢复 hot
     *
     * <p>调用方必须在<strong>写事务之外</strong>调用，避免 K8s Ready 等待握持 DB 连接（B1）。</p>
     *
     * @param runtimeId Runtime；不可空
     * @param conversationId 会话；不可空
     */
    public void ensureWarmForConversation(UUID runtimeId, UUID conversationId) {
        Objects.requireNonNull(runtimeId, "runtimeId");
        Objects.requireNonNull(conversationId, "conversationId");
        Instant now = Instant.now(clock);
        var workload = workloads.findByRuntimeId(runtimeId).orElse(null);
        if (workload == null) {
            return;
        }
        var snapshot = conversationStates.getOrDefault(conversationId);
        if (workload.poolState() == RuntimePoolState.WARM
                && snapshot.reclaimState() == ConversationReclaimState.HOT) {
            return;
        }
        if (!leases.tryAcquire(LEASE_KEY, owner, leaseTtl, now)) {
            waitUntilWarm(workload);
            // 对端拉起后仍清本会话 sticky，避免 peer wake 未覆盖到本 conversation 的旧 IP
            conversationStates.clearSticky(conversationId, Instant.now(clock));
            conversationStates.setReclaimState(conversationId, ConversationReclaimState.HOT, Instant.now(clock));
            return;
        }
        wakePool(workload, Instant.now(clock));
        conversationStates.clearSticky(conversationId, Instant.now(clock));
        conversationStates.setReclaimState(conversationId, ConversationReclaimState.HOT, Instant.now(clock));
        renewLeaseOrThrow();
    }

    /**
     * drain：松/删 PDB → 压 HPA → scale→0 → 仅 waitReady 成功才标 COLD，并清 sticky
     *
     * @param workload 绑定；不可空
     * @param now 开始时刻；不可空
     */
    void reclaimPool(RuntimePoolWorkloadRepository.Workload workload, Instant now) {
        LOG.info("draining pool runtime={} ns={} deploy={}",
                workload.runtimeId(), workload.namespace(), workload.deploymentName());
        workloads.updatePoolState(workload.runtimeId(), RuntimePoolState.DRAIN, now);
        conversationStates.markRuntimeConversations(workload.runtimeId(), ConversationReclaimState.RECLAIMING, now);
        // PDB-AUTO：先松/删 PDB，再 HPA/scale，避免 minAvailable=1 卡住收光
        kubernetes.drainPdb(workload.namespace(), workload.deploymentName());
        kubernetes.drainHpa(workload.namespace(), workload.hpaName(), 0);
        kubernetes.scaleDeployment(workload.namespace(), workload.deploymentName(), 0);
        boolean ready = waitReadyHoldingLease(
                workload.namespace(), workload.deploymentName(), 0);
        if (!ready) {
            // B3：超时保持 DRAIN，禁止伪造成 COLD
            LOG.error("pool drain waitReady timed out; leaving DRAIN runtime={} ns={} deploy={}",
                    workload.runtimeId(), workload.namespace(), workload.deploymentName());
            throw new IllegalStateException("pool drain timed out for runtime " + workload.runtimeId());
        }
        renewLeaseOrThrow();
        Instant done = Instant.now(clock);
        workloads.updatePoolState(workload.runtimeId(), RuntimePoolState.COLD, done);
        conversationStates.markRuntimeConversations(workload.runtimeId(), ConversationReclaimState.COLD, done);
        // 冷池后旧 Pod IP 全失效：整 runtime 清 sticky，冷续首 turn 走 Service 再钉
        conversationStates.clearStickyForRuntime(workload.runtimeId(), done);
    }

    /**
     * wake：scale→N → Ready → 恢复 HPA/PDB → WARM
     *
     * @param workload 绑定；不可空
     * @param now 开始时刻；不可空
     */
    void wakePool(RuntimePoolWorkloadRepository.Workload workload, Instant now) {
        LOG.info("waking pool runtime={} ns={} deploy={} n={}",
                workload.runtimeId(), workload.namespace(), workload.deploymentName(), workload.warmReplicas());
        workloads.updatePoolState(workload.runtimeId(), RuntimePoolState.DRAIN, now);
        // 拉起前清 sticky：防止 ensureWarm 与旧 endpoint 竞态（冷续 HttpConnectTimeout）
        conversationStates.clearStickyForRuntime(workload.runtimeId(), now);
        kubernetes.scaleDeployment(workload.namespace(), workload.deploymentName(), workload.warmReplicas());
        boolean ready = waitReadyHoldingLease(
                workload.namespace(), workload.deploymentName(), workload.warmReplicas());
        if (!ready) {
            LOG.error("pool wake waitReady timed out; leaving DRAIN runtime={}", workload.runtimeId());
            throw new IllegalStateException("pool wake timed out for runtime " + workload.runtimeId());
        }
        renewLeaseOrThrow();
        kubernetes.resumeHpa(workload.namespace(), workload.hpaName(), workload.deploymentName(),
                Math.max(1, workload.warmReplicas()), Math.max(maxReplicas, workload.warmReplicas()));
        // PDB-AUTO：温池恢复 minAvailable=1（与 tip pdb.yaml 合同一致）
        kubernetes.resumePdb(workload.namespace(), workload.deploymentName(), workload.deploymentName(), 1);
        Instant done = Instant.now(clock);
        workloads.updatePoolState(workload.runtimeId(), RuntimePoolState.WARM, done);
        conversationStates.markRuntimeConversations(workload.runtimeId(), ConversationReclaimState.HOT, done);
    }

    /**
     * 分片等待 Ready，并在等待中按 TTL/2 续租（B2 / I7）
     *
     * @param namespace 命名空间；不可空
     * @param deploymentName Deployment；不可空
     * @param desiredReplicas 期望就绪数；≥0
     * @return true 表示预算内就绪
     */
    boolean waitReadyHoldingLease(String namespace, String deploymentName, int desiredReplicas) {
        long deadline = System.currentTimeMillis() + readyTimeoutMs;
        while (System.currentTimeMillis() < deadline) {
            renewLeaseOrThrow();
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                break;
            }
            // 分片不超过续租间隔，保证 waitReady 阻塞期间也能回来心跳
            long slice = Math.min(leaseHeartbeatMs, remaining);
            if (kubernetes.waitReady(namespace, deploymentName, desiredReplicas, slice)) {
                return true;
            }
        }
        return false;
    }

    private void waitUntilWarm(RuntimePoolWorkloadRepository.Workload workload) {
        long deadline = System.currentTimeMillis() + readyTimeoutMs;
        while (System.currentTimeMillis() < deadline) {
            var current = workloads.findByRuntimeId(workload.runtimeId()).orElse(workload);
            if (current.poolState() == RuntimePoolState.WARM) {
                return;
            }
            try {
                Thread.sleep(Math.min(500L, leaseHeartbeatMs));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted waiting for pool warm");
            }
        }
        throw new IllegalStateException("timed out waiting for peer leader to warm pool");
    }

    /**
     * 续租；失败则抛错，禁止在过期后继续写池态
     */
    void renewLeaseOrThrow() {
        Instant now = Instant.now(clock);
        // 心跳失败时尝试重抢；两者皆败则必须停手（合并嵌套 if，满足 S1066）
        if (!leases.heartbeat(LEASE_KEY, owner, leaseTtl, now)
                && !leases.tryAcquire(LEASE_KEY, owner, leaseTtl, now)) {
            throw new IllegalStateException("lost pool-reclaim leader lease");
        }
    }
}
