package io.ecochain.weaver.platform.application.lockfile;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.application.ResourceNotFoundException;
import io.ecochain.weaver.platform.domain.model.LockBuildStatus;
import io.ecochain.weaver.platform.domain.model.LockContribution;
import io.ecochain.weaver.platform.domain.model.LockEventRecord;
import io.ecochain.weaver.platform.domain.model.LockEventType;
import io.ecochain.weaver.platform.domain.model.LockQueueStatus;
import io.ecochain.weaver.platform.domain.model.LockReadyVersion;
import io.ecochain.weaver.platform.domain.model.LockState;
import io.ecochain.weaver.platform.domain.repository.LockfileRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * lockfile 注册、并集、B1 发号与 B2 latest 语义
 */
@Service
public class LockfileService {
    private static final Logger LOG = LoggerFactory.getLogger(LockfileService.class);
    private static final String RESOURCE_LOCKFILE = "lockfile";

    private final LockfileRepository lockfiles;
    private final Clock clock;
    private final ObjectMapper json;

    /**
     * @param lockfiles 仓储；不可空
     * @param clock 时钟；不可空
     * @param json 事件 payload 序列化；不可空
     */
    public LockfileService(LockfileRepository lockfiles, Clock clock, ObjectMapper json) {
        this.lockfiles = Objects.requireNonNull(lockfiles, "lockfiles");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.json = Objects.requireNonNull(json, "json");
    }

    /**
     * 注册一份贡献：校验通过才进并集；digest 变化才发 lock.changed
     *
     * @param command 已解析请求；不可空
     * @return 201/200 共用的响应体
     */
    @Transactional
    public LockfileApi.ContributionResponse register(LockfileApi.ContributionCommand command) {
        Objects.requireNonNull(command, "command");
        Instant now = Instant.now(clock);
        lockfiles.lockExclusive();
        Optional<LockContribution> existing = lockfiles.findContribution(
                command.sourceKind(), command.sourceId(), command.version());
        if (existing.isPresent()) {
            if (!Objects.equals(existing.get().contributionDigest(), command.contributionDigest())) {
                throw new LockfileException(LockfileException.Kind.VERSION_IMMUTABLE);
            }
            LockState state = lockfiles.findState().orElseThrow(() -> new ResourceNotFoundException(RESOURCE_LOCKFILE));
            return new LockfileApi.ContributionResponse(
                    command.sourceKind().wire(), command.sourceId(), command.version(),
                    command.contributionDigest(), state.stateDigest(), false, false);
        }
        LockContribution row = new LockContribution(command.sourceKind(), command.sourceId(), command.version(),
                command.lockfileText(), command.contributionDigest(), now);
        if (!lockfiles.insertContribution(row)) {
            // 未持锁的并发写入：再读一次决定幂等或不可变冲突
            LockContribution committed = lockfiles.findContribution(
                            command.sourceKind(), command.sourceId(), command.version())
                    .orElseThrow(() -> new LockfileException(LockfileException.Kind.INVALID_REQUEST));
            if (!Objects.equals(committed.contributionDigest(), command.contributionDigest())) {
                throw new LockfileException(LockfileException.Kind.VERSION_IMMUTABLE);
            }
            LockState state = lockfiles.findState().orElseThrow(() -> new ResourceNotFoundException(RESOURCE_LOCKFILE));
            return new LockfileApi.ContributionResponse(
                    command.sourceKind().wire(), command.sourceId(), command.version(),
                    command.contributionDigest(), state.stateDigest(), false, false);
        }
        PnpmLockMerge.Result merged = PnpmLockMerge.mergeContributions(lockfiles.listContributions());
        Optional<LockState> current = lockfiles.findState();
        boolean digestChanged = current.isEmpty() || !Objects.equals(current.get().stateDigest(), merged.stateDigest());
        if (!digestChanged) {
            LOG.info("lockfile contribution idempotent digest={} status={} attempts={}",
                    merged.stateDigest(), current.get().status().wire(), current.get().buildAttempts());
            return new LockfileApi.ContributionResponse(
                    command.sourceKind().wire(), command.sourceId(), command.version(),
                    command.contributionDigest(), merged.stateDigest(), true, false);
        }
        // Re-activating an already built union after a historical rollback must not
        // leave the target pending forever (the builder skips a known version).
        var retained = lockfiles.findVersionByDigest(merged.stateDigest());
        if (retained.isPresent()) {
            var ready = retained.get();
            lockfiles.upsertState(new LockState(ready.stateDigest(), ready.content(), LockQueueStatus.READY,
                    ready.version(), 0, null, now));
            lockfiles.insertEvent(LockEventType.UPDATED, ready.stateDigest(),
                    payload(LockEventType.UPDATED, ready.stateDigest(), ready.version(), ready.imageRef(), now), now);
            return new LockfileApi.ContributionResponse(command.sourceKind().wire(), command.sourceId(),
                    command.version(), command.contributionDigest(), ready.stateDigest(), true, true);
        }
        Long lastReady = current.map(LockState::lastReadyVersion).orElse(null);
        LockState next = new LockState(merged.stateDigest(), merged.yaml(), LockQueueStatus.PENDING,
                lastReady, 0, null, now);
        lockfiles.upsertSnapshot(merged.stateDigest(), merged.yaml(), now);
        lockfiles.upsertState(next);
        lockfiles.insertEvent(LockEventType.CHANGED, merged.stateDigest(),
                payload(LockEventType.CHANGED, merged.stateDigest(), null, null, now), now);
        LOG.info("lockfile state changed digest={} status={} attempts={} lastReady={}",
                merged.stateDigest(), next.status().wire(), next.buildAttempts(), lastReady);
        return new LockfileApi.ContributionResponse(
                command.sourceKind().wire(), command.sourceId(), command.version(),
                command.contributionDigest(), merged.stateDigest(), true, true);
    }

    /** Queue one operator-authorized attempt, retaining its counter across replays. */
    @Transactional
    public LockfileApi.LatestResponse retry(LockfileApi.RetryCommand command) {
        lockfiles.lockExclusive();
        LockState current = lockfiles.findState()
                .orElseThrow(() -> new LockfileException(LockfileException.Kind.DIGEST_MISMATCH));
        if (current.status() != LockQueueStatus.FAILED || !current.stateDigest().equals(command.stateDigest())
                || current.buildAttempts() != command.expectedAttempts()
                || current.buildAttempts() < LockfileApi.AUTO_BUILD_ATTEMPTS
                || current.buildAttempts() == Integer.MAX_VALUE) {
            throw new LockfileException(LockfileException.Kind.DIGEST_MISMATCH);
        }
        // Legacy snapshots can contain malformed YAML even when the semantic digest is unchanged.
        PnpmLockMerge.Result merged = PnpmLockMerge.mergeContributions(lockfiles.listContributions());
        if (lockfiles.findVersionByDigest(merged.stateDigest()).isPresent()) {
            throw new LockfileException(LockfileException.Kind.DIGEST_MISMATCH);
        }
        Instant now = Instant.now(clock);
        lockfiles.upsertSnapshot(merged.stateDigest(), merged.yaml(), now);
        lockfiles.upsertState(new LockState(merged.stateDigest(), merged.yaml(), LockQueueStatus.PENDING,
                current.lastReadyVersion(), current.buildAttempts(), null, now));
        lockfiles.insertEvent(LockEventType.CHANGED, merged.stateDigest(),
                payload(LockEventType.CHANGED, merged.stateDigest(), null, null, now), now);
        return latest();
    }

    /**
     * B2：content/stateDigest 永远当前状态；lockVersion 仅当前 digest 已 ready
     *
     * @return latest 响应
     */
    @Transactional(readOnly = true)
    public LockfileApi.LatestResponse latest() {
        LockState state = lockfiles.findState().orElseThrow(() -> new ResourceNotFoundException(RESOURCE_LOCKFILE));
        Long lockVersion = lockfiles.findVersionByDigest(state.stateDigest())
                .map(LockReadyVersion::version)
                .orElse(null);
        return new LockfileApi.LatestResponse(
                state.stateDigest(),
                state.content(),
                state.status().wire(),
                lockVersion,
                state.lastReadyVersion(),
                state.buildAttempts(),
                state.lastFailureCode() == null ? null : state.lastFailureCode().wire());
    }

    /**
     * 按 Weaver 发号查询历史 ready content；无自动回滚 API
     *
     * @param version lockVersion
     * @return 历史版本
     */
    @Transactional(readOnly = true)
    public LockfileApi.VersionResponse version(long version) {
        if (version < 1) {
            throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
        }
        LockReadyVersion row = lockfiles.findVersion(version)
                .orElseThrow(() -> new ResourceNotFoundException("lockfile version"));
        return new LockfileApi.VersionResponse(row.version(), row.stateDigest(), row.content(),
                row.imageRef(), row.createdAt());
    }

    /**
     * @param after 已消费最大 id；小于 0 视为非法
     * @return 后续事件
     */
    @Transactional(readOnly = true)
    public LockfileApi.EventListResponse events(long after) {
        if (after < 0) {
            throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
        }
        List<LockfileApi.EventResponse> items = new ArrayList<>();
        for (LockEventRecord event : lockfiles.listEventsAfter(after)) {
            items.add(toEvent(event));
        }
        return new LockfileApi.EventListResponse(List.copyOf(items));
    }

    /**
     * builder 回传：请求不带 lockVersion；成功由序列发号；同 digest 幂等复用
     *
     * @param callback 回传；不可空
     * @return 分配结果
     */
    @Transactional
    public LockfileApi.BuildResponse reportBuild(LockfileApi.BuildCallback callback) {
        Objects.requireNonNull(callback, "callback");
        Instant now = Instant.now(clock);
        lockfiles.lockExclusive();
        Optional<LockReadyVersion> existing = lockfiles.findVersionByDigest(callback.stateDigest());
        if (existing.isPresent()) {
            // T4：同 stateDigest 不重复发号
            LockReadyVersion row = existing.get();
            LOG.info("lockfile build replay digest={} lockVersion={}", row.stateDigest(), row.version());
            return new LockfileApi.BuildResponse(row.version(), row.stateDigest(), LockQueueStatus.READY.wire());
        }
        String snapshot = lockfiles.findSnapshot(callback.stateDigest())
                .orElseThrow(() -> new LockfileException(LockfileException.Kind.DIGEST_MISMATCH));
        LockState current = lockfiles.findState().orElseThrow(() -> new ResourceNotFoundException(RESOURCE_LOCKFILE));
        boolean matchesCurrent = Objects.equals(current.stateDigest(), callback.stateDigest());
        if (callback.buildStatus() == LockBuildStatus.READY) {
            return persistReady(callback, snapshot, current, matchesCurrent, now);
        }
        return persistFailed(callback, current, matchesCurrent, now);
    }

    /**
     * B1：序列发号并写入 ready；摘要漂移时只保留历史制品，仍待构建的目标补发 lock.changed
     *
     * @param callback 成功回传
     * @param snapshot 该 digest 的 YAML
     * @param current 当前状态行
     * @param matchesCurrent 回传 digest 是否等于当前状态
     * @param now 当前时间
     * @return 带 lockVersion 的响应
     */
    private LockfileApi.BuildResponse persistReady(LockfileApi.BuildCallback callback, String snapshot,
                                                   LockState current, boolean matchesCurrent, Instant now) {
        long version = lockfiles.nextVersion();
        lockfiles.insertVersion(new LockReadyVersion(version, callback.stateDigest(), snapshot,
                callback.imageRef(), now));
        if (matchesCurrent) {
            lockfiles.insertEvent(LockEventType.UPDATED, callback.stateDigest(),
                    payload(LockEventType.UPDATED, callback.stateDigest(), version, callback.imageRef(), now), now);
            LockState ready = current.ready(version, now);
            lockfiles.upsertState(ready);
            LOG.info("lockfile ready digest={} lockVersion={} imageRefPresent={}",
                    callback.stateDigest(), version, callback.imageRef() != null);
            return new LockfileApi.BuildResponse(version, callback.stateDigest(), LockQueueStatus.READY.wire());
        }
        // An obsolete build is history only. Never reopen READY, reset a newer retry
        // budget, or move the deployment pointer based on the order of callbacks.
        if (current.status() == LockQueueStatus.PENDING) {
            lockfiles.insertEvent(LockEventType.CHANGED, current.stateDigest(),
                    payload(LockEventType.CHANGED, current.stateDigest(), null, null, now), now);
        }
        LOG.info("historical lockfile build digest={} lockVersion={} currentDigest={}",
                callback.stateDigest(), version, current.stateDigest());
        return new LockfileApi.BuildResponse(version, callback.stateDigest(), LockQueueStatus.READY.wire());
    }

    /**
     * 失败不插 lock_version；仅当前 digest 累计 attempts，上限 3 后告警
     *
     * @param callback 失败回传
     * @param current 当前状态行
     * @param matchesCurrent 是否针对当前 digest
     * @param now 当前时间
     * @return lockVersion 为 null 的失败响应
     */
    private LockfileApi.BuildResponse persistFailed(LockfileApi.BuildCallback callback, LockState current,
                                                    boolean matchesCurrent, Instant now) {
        if (!matchesCurrent || (callback.expectedAttempts() != null
                && callback.expectedAttempts() != current.buildAttempts())) {
            LOG.info("lockfile stale digest failed digest={} failureCode={} currentDigest={}",
                    callback.stateDigest(), callback.failureCode().wire(), current.stateDigest());
            return new LockfileApi.BuildResponse(null, callback.stateDigest(), LockQueueStatus.FAILED.wire());
        }
        // 超限后的重复回传保持 failed，不再累加；未超限的再次失败视为新的一次构建尝试
        if (current.buildAttempts() >= LockfileApi.AUTO_BUILD_ATTEMPTS
                && (current.status() != LockQueueStatus.PENDING || callback.expectedAttempts() == null)) {
            return new LockfileApi.BuildResponse(null, current.stateDigest(), LockQueueStatus.FAILED.wire());
        }
        int attempts = current.buildAttempts() + 1;
        LockState failed = current.failed(attempts, callback.failureCode(), now);
        lockfiles.upsertState(failed);
        if (attempts < LockfileApi.AUTO_BUILD_ATTEMPTS) {
            lockfiles.insertEvent(LockEventType.CHANGED, current.stateDigest(),
                    payload(LockEventType.CHANGED, current.stateDigest(), null, null, now), now);
            LOG.info("lockfile build failed digest={} failureCode={} attempts={}",
                    current.stateDigest(), callback.failureCode().wire(), attempts);
        } else {
            LOG.error("lockfile build retry exhausted digest={} failureCode={} attempts={}",
                    current.stateDigest(), callback.failureCode().wire(), attempts);
        }
        return new LockfileApi.BuildResponse(null, current.stateDigest(), LockQueueStatus.FAILED.wire());
    }

    /**
     * 组装 operator 事件 JSON；不含 lock 正文
     *
     * @param type 事件种类
     * @param stateDigest digest
     * @param lockVersion updated 时的版本；changed 为 null
     * @param imageRef updated 时的镜像；changed 为 null
     * @param at 事件时间
     * @return JSON 对象文本
     */
    private String payload(LockEventType type, String stateDigest, Long lockVersion, String imageRef, Instant at) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put(LockfileJsonFields.EVENT, type.wire());
        body.put(LockfileJsonFields.STATE_DIGEST, stateDigest);
        body.put(LockfileJsonFields.AT, at.toString());
        if (type == LockEventType.UPDATED) {
            body.put(LockfileJsonFields.LOCK_VERSION, lockVersion);
            body.put(LockfileJsonFields.IMAGE_REF, imageRef);
        }
        try {
            return json.writeValueAsString(body);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("lock event payload", failure);
        }
    }

    /**
     * @param event 持久化事件
     * @return HTTP 投影
     */
    private LockfileApi.EventResponse toEvent(LockEventRecord event) {
        try {
            JsonNode payload = json.readTree(event.payloadJson());
            Long lockVersion = payload.hasNonNull(LockfileJsonFields.LOCK_VERSION)
                    ? payload.get(LockfileJsonFields.LOCK_VERSION).longValue() : null;
            String imageRef = payload.hasNonNull(LockfileJsonFields.IMAGE_REF)
                    ? payload.get(LockfileJsonFields.IMAGE_REF).textValue() : null;
            Instant at = payload.hasNonNull(LockfileJsonFields.AT)
                    ? Instant.parse(payload.get(LockfileJsonFields.AT).textValue()) : event.createdAt();
            return new LockfileApi.EventResponse(event.id(), event.type().wire(), event.stateDigest(),
                    lockVersion, imageRef, at);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("lock event payload", failure);
        }
    }
}
