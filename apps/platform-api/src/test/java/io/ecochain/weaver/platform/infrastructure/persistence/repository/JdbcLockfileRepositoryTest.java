package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import io.ecochain.weaver.platform.domain.model.LockContribution;
import io.ecochain.weaver.platform.domain.model.LockEventRecord;
import io.ecochain.weaver.platform.domain.model.LockEventType;
import io.ecochain.weaver.platform.domain.model.LockFailureCode;
import io.ecochain.weaver.platform.domain.model.LockQueueStatus;
import io.ecochain.weaver.platform.domain.model.LockReadyVersion;
import io.ecochain.weaver.platform.domain.model.LockSourceKind;
import io.ecochain.weaver.platform.domain.model.LockState;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.RowMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 无 Docker 的 JDBC 适配器单测，覆盖 Argo {@code -Ppr-gate} 扫不到的 IntegrationTest 路径
 */
class JdbcLockfileRepositoryTest {
    private static final Instant NOW = Instant.parse("2026-11-09T12:00:00Z");
    private static final OffsetDateTime NOW_UTC = OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC);
    private static final String DIGEST = "sha256:" + "a".repeat(64);
    private static final String IMAGE = "registry.example/weaver@sha256:" + "b".repeat(64);

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final JdbcLockfileRepository repository = new JdbcLockfileRepository(jdbc);

    /**
     * 拒绝空 JDBC 依赖，避免运行期 NPE 落到更深处
     */
    @Test
    void constructorRejectsNullJdbc() {
        assertThatThrownBy(() -> new JdbcLockfileRepository(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("jdbc");
    }

    /**
     * 事务锁走 advisory lock；extractor 会被调用一次
     */
    @Test
    @SuppressWarnings("unchecked")
    void lockExclusiveInvokesAdvisoryLockExtractor() {
        when(jdbc.query(anyString(), any(ResultSetExtractor.class))).thenAnswer(invocation -> {
            ResultSetExtractor<Void> extractor = invocation.getArgument(1);
            return extractor.extractData(mock(ResultSet.class));
        });
        repository.lockExclusive();
        verify(jdbc).query(anyString(), any(ResultSetExtractor.class));
    }

    /**
     * 贡献查找会走 RowMapper，空列表表示未登记
     */
    @Test
    @SuppressWarnings("unchecked")
    void findContributionMapsRowOrEmpty() {
        when(jdbc.query(anyString(), any(RowMapper.class), eq("platform"), eq("root"), eq("v1")))
                .thenAnswer(invocation -> List.of(invocation.<RowMapper<LockContribution>>getArgument(1)
                        .mapRow(contributionResultSet(), 0)))
                .thenReturn(List.of());
        assertThat(repository.findContribution(LockSourceKind.PLATFORM, "root", "v1")).contains(
                new LockContribution(LockSourceKind.PLATFORM, "root", "v1", "yaml", DIGEST, NOW));
        assertThat(repository.findContribution(LockSourceKind.PLATFORM, "root", "v1")).isEmpty();
        assertThatThrownBy(() -> repository.findContribution(null, "root", "v1"))
                .isInstanceOf(NullPointerException.class);
    }

    /**
     * 插入成功返回 true；主键冲突返回 false 而不是抛错
     */
    @Test
    void insertContributionReturnsFalseOnDuplicate() {
        LockContribution row = new LockContribution(
                LockSourceKind.PLATFORM, "root", "v1", "yaml", DIGEST, NOW);
        when(jdbc.update(anyString(), eq("platform"), eq("root"), eq("v1"), eq("yaml"), eq(DIGEST), eq(NOW_UTC)))
                .thenReturn(1)
                .thenThrow(new DuplicateKeyException("dup"))
                .thenReturn(0);
        assertThat(repository.insertContribution(row)).isTrue();
        assertThat(repository.insertContribution(row)).isFalse();
        assertThat(repository.insertContribution(row)).isFalse();
        assertThatThrownBy(() -> repository.insertContribution(null))
                .isInstanceOf(NullPointerException.class);
    }

    /**
     * 列表按登记顺序映射全部贡献
     */
    @Test
    @SuppressWarnings("unchecked")
    void listContributionsMapsRows() {
        when(jdbc.query(anyString(), any(RowMapper.class))).thenAnswer(invocation -> List.of(
                invocation.<RowMapper<LockContribution>>getArgument(1).mapRow(contributionResultSet(), 0)));
        assertThat(repository.listContributions()).containsExactly(
                new LockContribution(LockSourceKind.PLATFORM, "root", "v1", "yaml", DIGEST, NOW));
    }

    /**
     * 当前状态可空；失败码可空或为 BUILD_FAILED
     */
    @Test
    @SuppressWarnings("unchecked")
    void findStateMapsPendingAndFailed() {
        when(jdbc.query(anyString(), any(RowMapper.class)))
                .thenAnswer(invocation -> List.of(invocation.<RowMapper<LockState>>getArgument(1)
                        .mapRow(stateResultSet(null, "pending"), 0)))
                .thenAnswer(invocation -> List.of(invocation.<RowMapper<LockState>>getArgument(1)
                        .mapRow(stateResultSet("BUILD_FAILED", "failed"), 0)))
                .thenReturn(List.of());
        assertThat(repository.findState()).contains(new LockState(
                DIGEST, "yaml", LockQueueStatus.PENDING, 3L, 0, null, NOW));
        assertThat(repository.findState()).contains(new LockState(
                DIGEST, "yaml", LockQueueStatus.FAILED, 3L, 2, LockFailureCode.BUILD_FAILED, NOW));
        assertThat(repository.findState()).isEmpty();
    }

    /**
     * 状态 upsert 与 snapshot 写入走 update；snapshot 查找走 mapper
     */
    @Test
    @SuppressWarnings("unchecked")
    void upsertsStateAndSnapshotThenReadsSnapshot() {
        LockState state = new LockState(DIGEST, "yaml", LockQueueStatus.READY, 1L, 0, null, NOW);
        when(jdbc.update(anyString(), eq(DIGEST), eq("yaml"), eq("ready"), eq(1L), eq(0),
                eq(null), eq(NOW_UTC))).thenReturn(1);
        when(jdbc.update(anyString(), eq(DIGEST), eq("yaml"), eq(NOW_UTC))).thenReturn(1);
        when(jdbc.query(anyString(), any(RowMapper.class), eq(DIGEST)))
                .thenAnswer(invocation -> List.of(invocation.<RowMapper<String>>getArgument(1)
                        .mapRow(snapshotResultSet(), 0)))
                .thenReturn(List.of());
        repository.upsertState(state);
        repository.upsertSnapshot(DIGEST, "yaml", NOW);
        assertThat(repository.findSnapshot(DIGEST)).contains("yaml");
        assertThat(repository.findSnapshot(DIGEST)).isEmpty();
        assertThatThrownBy(() -> repository.upsertState(null)).isInstanceOf(NullPointerException.class);
    }

    /**
     * Weaver 发号：序列值有效才返回；null 视为基础设施故障
     */
    @Test
    void nextVersionRejectsNullSequence() {
        when(jdbc.queryForObject(anyString(), eq(Long.class))).thenReturn(9L).thenReturn(null);
        assertThat(repository.nextVersion()).isEqualTo(9L);
        assertThatThrownBy(repository::nextVersion)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("lock_version_seq");
    }

    /**
     * 版本行插入必须影响 1 行；按号/按 digest 查询走同一 mapper
     */
    @Test
    @SuppressWarnings("unchecked")
    void insertAndFindVersion() {
        LockReadyVersion version = new LockReadyVersion(12L, DIGEST, "yaml", IMAGE, NOW);
        when(jdbc.update(anyString(), eq(12L), eq(DIGEST), eq("yaml"), eq(IMAGE), eq(NOW_UTC)))
                .thenReturn(1)
                .thenReturn(0);
        repository.insertVersion(version);
        assertThatThrownBy(() -> repository.insertVersion(version))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("lock_version");
        when(jdbc.query(anyString(), any(RowMapper.class), eq(12L)))
                .thenAnswer(invocation -> List.of(invocation.<RowMapper<LockReadyVersion>>getArgument(1)
                        .mapRow(versionResultSet(), 0)));
        when(jdbc.query(anyString(), any(RowMapper.class), eq(DIGEST)))
                .thenAnswer(invocation -> List.of(invocation.<RowMapper<LockReadyVersion>>getArgument(1)
                        .mapRow(versionResultSet(), 0)));
        assertThat(repository.findVersion(12L)).contains(version);
        assertThat(repository.findVersionByDigest(DIGEST)).contains(version);
        assertThatThrownBy(() -> repository.insertVersion(null)).isInstanceOf(NullPointerException.class);
    }

    /**
     * 事件插入失败要响；游标查询映射 lock.changed
     */
    @Test
    @SuppressWarnings("unchecked")
    void insertEventAndListAfterCursor() {
        when(jdbc.update(anyString(), eq("lock.changed"), eq(DIGEST), eq("{}"), eq(NOW_UTC)))
                .thenReturn(1)
                .thenReturn(0);
        repository.insertEvent(LockEventType.CHANGED, DIGEST, "{}", NOW);
        assertThatThrownBy(() -> repository.insertEvent(LockEventType.CHANGED, DIGEST, "{}", NOW))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("lock_event");
        when(jdbc.query(anyString(), any(RowMapper.class), eq(7L)))
                .thenAnswer(invocation -> List.of(invocation.<RowMapper<LockEventRecord>>getArgument(1)
                        .mapRow(eventResultSet(), 0)));
        assertThat(repository.listEventsAfter(7L)).containsExactly(
                new LockEventRecord(8L, LockEventType.CHANGED, DIGEST, "{}", NOW));
        assertThatThrownBy(() -> repository.insertEvent(null, DIGEST, "{}", NOW))
                .isInstanceOf(NullPointerException.class);
    }

    /**
     * @return 贡献行夹具
     */
    private static ResultSet contributionResultSet() throws SQLException {
        ResultSet rs = mock(ResultSet.class);
        when(rs.getString("source_kind")).thenReturn("platform");
        when(rs.getString("source_id")).thenReturn("root");
        when(rs.getString("version")).thenReturn("v1");
        when(rs.getString("lockfile_text")).thenReturn("yaml");
        when(rs.getString("contribution_digest")).thenReturn(DIGEST);
        when(rs.getObject("created_at", OffsetDateTime.class)).thenReturn(NOW_UTC);
        return rs;
    }

    /**
     * @param failureCode 失败码；可空
     * @param status 状态机取值
     * @return 状态行夹具
     */
    private static ResultSet stateResultSet(String failureCode, String status) throws SQLException {
        ResultSet rs = mock(ResultSet.class);
        when(rs.getString("state_digest")).thenReturn(DIGEST);
        when(rs.getString("content")).thenReturn("yaml");
        when(rs.getString("status")).thenReturn(status);
        when(rs.getObject("last_ready_version", Long.class)).thenReturn(3L);
        when(rs.getInt("build_attempts")).thenReturn("failed".equals(status) ? 2 : 0);
        when(rs.getString("last_failure_code")).thenReturn(failureCode);
        when(rs.getObject("updated_at", OffsetDateTime.class)).thenReturn(NOW_UTC);
        return rs;
    }

    /**
     * @return snapshot 内容行
     */
    private static ResultSet snapshotResultSet() throws SQLException {
        ResultSet rs = mock(ResultSet.class);
        when(rs.getString(1)).thenReturn("yaml");
        return rs;
    }

    /**
     * @return ready 版本行
     */
    private static ResultSet versionResultSet() throws SQLException {
        ResultSet rs = mock(ResultSet.class);
        when(rs.getLong("version")).thenReturn(12L);
        when(rs.getString("state_digest")).thenReturn(DIGEST);
        when(rs.getString("content")).thenReturn("yaml");
        when(rs.getString("image_ref")).thenReturn(IMAGE);
        when(rs.getObject("created_at", OffsetDateTime.class)).thenReturn(NOW_UTC);
        return rs;
    }

    /**
     * @return lock.changed 事件行
     */
    private static ResultSet eventResultSet() throws SQLException {
        ResultSet rs = mock(ResultSet.class);
        when(rs.getLong("id")).thenReturn(8L);
        when(rs.getString("event_type")).thenReturn("lock.changed");
        when(rs.getString("state_digest")).thenReturn(DIGEST);
        when(rs.getString("payload")).thenReturn("{}");
        when(rs.getObject("created_at", OffsetDateTime.class)).thenReturn(NOW_UTC);
        return rs;
    }
}
