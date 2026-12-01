package io.ecochain.weaver.platform.application.lockfile;

import io.ecochain.weaver.platform.domain.model.LockContribution;
import io.ecochain.weaver.platform.domain.model.LockEventRecord;
import io.ecochain.weaver.platform.domain.model.LockEventType;
import io.ecochain.weaver.platform.domain.model.LockReadyVersion;
import io.ecochain.weaver.platform.domain.model.LockSourceKind;
import io.ecochain.weaver.platform.domain.model.LockState;
import io.ecochain.weaver.platform.domain.repository.LockfileRepository;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 内存仓储，覆盖 T3/T4/T5 状态机而不启动 PostgreSQL
 */
final class LockfileRepositoryStub implements LockfileRepository {
    private final Map<String, LockContribution> contributions = new LinkedHashMap<>();
    private LockState state;
    private final Map<String, String> snapshots = new LinkedHashMap<>();
    private final Map<Long, LockReadyVersion> versions = new LinkedHashMap<>();
    private final Map<String, LockReadyVersion> versionsByDigest = new LinkedHashMap<>();
    private final List<LockEventRecord> events = new ArrayList<>();
    private long nextVersion = 1;
    private long nextEvent = 1;
    private LockContribution concurrentWinner;

    @Override
    public void lockExclusive() {
        // 内存桩无需事务锁；生产实现使用 pg_advisory_xact_lock 串行化发号
    }

    @Override
    public Optional<LockContribution> findContribution(LockSourceKind sourceKind, String sourceId, String version) {
        return Optional.ofNullable(contributions.get(key(sourceKind, sourceId, version)));
    }

    @Override
    public boolean insertContribution(LockContribution contribution) {
        String identity = key(contribution.sourceKind(), contribution.sourceId(), contribution.version());
        if (concurrentWinner != null
                && Objects.equals(identity, key(concurrentWinner.sourceKind(), concurrentWinner.sourceId(),
                concurrentWinner.version()))) {
            contributions.put(identity, concurrentWinner);
            concurrentWinner = null;
            return false;
        }
        if (contributions.containsKey(identity)) {
            return false;
        }
        contributions.put(identity, contribution);
        return true;
    }

    @Override
    public List<LockContribution> listContributions() {
        // LinkedHashMap 插入序即登记序；固定时钟下不能再按 source_kind 字母重排
        return List.copyOf(contributions.values());
    }

    @Override
    public Optional<LockState> findState() {
        return Optional.ofNullable(state);
    }

    @Override
    public void upsertState(LockState state) {
        this.state = Objects.requireNonNull(state, "state");
    }

    @Override
    public void upsertSnapshot(String stateDigest, String content, Instant now) {
        snapshots.putIfAbsent(stateDigest, content);
    }

    @Override
    public Optional<String> findSnapshot(String stateDigest) {
        return Optional.ofNullable(snapshots.get(stateDigest));
    }

    @Override
    public long nextVersion() {
        return nextVersion++;
    }

    @Override
    public void insertVersion(LockReadyVersion version) {
        if (versionsByDigest.containsKey(version.stateDigest())) {
            throw new IllegalStateException("duplicate digest");
        }
        versions.put(version.version(), version);
        versionsByDigest.put(version.stateDigest(), version);
    }

    @Override
    public Optional<LockReadyVersion> findVersion(long version) {
        return Optional.ofNullable(versions.get(version));
    }

    @Override
    public Optional<LockReadyVersion> findVersionByDigest(String stateDigest) {
        return Optional.ofNullable(versionsByDigest.get(stateDigest));
    }

    @Override
    public void insertEvent(LockEventType type, String stateDigest, String payloadJson, Instant now) {
        events.add(new LockEventRecord(nextEvent++, type, stateDigest, payloadJson, now));
    }

    @Override
    public List<LockEventRecord> listEventsAfter(long after) {
        return events.stream().filter(event -> event.id() > after).toList();
    }

    /**
     * 模拟未持锁并发：find 时还看不见，insert 时已有赢家
     *
     * @param winner 并发已提交的贡献
     */
    void arrangeConcurrentInsert(LockContribution winner) {
        this.concurrentWinner = Objects.requireNonNull(winner, "winner");
    }

    /**
     * @return 已落库 ready 行数
     */
    int versionCount() {
        return versions.size();
    }

    private static String key(LockSourceKind kind, String sourceId, String version) {
        return kind.wire() + "\0" + sourceId + "\0" + version;
    }
}
