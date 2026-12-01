package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import io.ecochain.weaver.platform.domain.model.ConversationReclaimState;
import io.ecochain.weaver.platform.domain.repository.ConversationPoolStateRepository;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.ResultSet;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 会话池旁表 SQL 适配器单测：参数绑定与行映射（真实 SQL 由集成测覆盖）
 */
class JdbcConversationPoolStateRepositoryTest {
    private static final Instant NOW = Instant.parse("2026-10-31T02:00:00Z");
    private static final UUID CONVERSATION = UUID.fromString("aaaaaaaa-1111-4111-8111-111111111111");
    private static final UUID RUNTIME = UUID.fromString("bbbbbbbb-2222-4222-8222-222222222222");

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final JdbcConversationPoolStateRepository repository = new JdbcConversationPoolStateRepository(jdbc);

    @Test
    @SuppressWarnings("unchecked")
    void getOrDefaultFallsBackWhenMissing() {
        when(jdbc.query(anyString(), any(RowMapper.class), eq(CONVERSATION))).thenReturn(List.of());

        ConversationPoolStateRepository.Snapshot snapshot = repository.getOrDefault(CONVERSATION);

        assertThat(snapshot.conversationId()).isEqualTo(CONVERSATION);
        assertThat(snapshot.reclaimState()).isEqualTo(ConversationReclaimState.HOT);
        assertThat(snapshot.updatedAt()).isEqualTo(Instant.EPOCH);
    }

    @Test
    @SuppressWarnings("unchecked")
    void findMapsStickyColumnsIncludingNullStickyAt() throws Exception {
        ResultSet withSticky = row("hot", "replica-a", "http://10.0.0.1:8092", true);
        ResultSet withoutStickyAt = row("cold", null, null, false);
        when(jdbc.query(anyString(), any(RowMapper.class), eq(CONVERSATION)))
                .thenAnswer(invocation -> List.of(invocation.getArgument(1, RowMapper.class).mapRow(withSticky, 0)))
                .thenAnswer(invocation -> List.of(invocation.getArgument(1, RowMapper.class).mapRow(withoutStickyAt, 0)));

        ConversationPoolStateRepository.Snapshot pinned = repository.find(CONVERSATION).orElseThrow();
        assertThat(pinned.stickyReplicaId()).isEqualTo("replica-a");
        assertThat(pinned.stickyEndpoint()).isEqualTo("http://10.0.0.1:8092");
        assertThat(pinned.stickyUpdatedAt()).isEqualTo(NOW);

        ConversationPoolStateRepository.Snapshot cold = repository.find(CONVERSATION).orElseThrow();
        assertThat(cold.reclaimState()).isEqualTo(ConversationReclaimState.COLD);
        assertThat(cold.stickyUpdatedAt()).isNull();
    }

    @Test
    void writesBindConversationAndRuntimeIds() {
        repository.setReclaimState(CONVERSATION, ConversationReclaimState.RECLAIMING, NOW);
        verify(jdbc).update(anyString(), eq(CONVERSATION), eq("reclaiming"),
                eq(OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC)));

        repository.pinSticky(CONVERSATION, "r1", "http://x", NOW);
        verify(jdbc).update(anyString(), eq(CONVERSATION), eq("r1"), eq("http://x"),
                eq(OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC)),
                eq(OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC)));

        repository.clearSticky(CONVERSATION, NOW);
        verify(jdbc).update(anyString(), eq(CONVERSATION), eq(OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC)));

        repository.setIdleTtlSeconds(CONVERSATION, 120, NOW);
        verify(jdbc).update(anyString(), eq(CONVERSATION), eq(120),
                eq(OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC)));

        when(jdbc.update(anyString(),
                eq(OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC)), eq(RUNTIME))).thenReturn(3);
        assertThat(repository.clearStickyForRuntime(RUNTIME, NOW)).isEqualTo(3);

        when(jdbc.update(anyString(), any(), any(), any())).thenReturn(2);
        assertThat(repository.markRuntimeConversations(RUNTIME, ConversationReclaimState.COLD, NOW)).isEqualTo(2);
    }

    @Test
    @SuppressWarnings("unchecked")
    void listIdleHotConversationsAndHasActiveSince() {
        when(jdbc.query(anyString(), any(RowMapper.class), eq(RUNTIME), any(), eq(5)))
                .thenReturn(List.of(CONVERSATION));
        when(jdbc.queryForObject(anyString(), eq(Boolean.class), eq(RUNTIME), any())).thenReturn(true, (Boolean) null);
        when(jdbc.queryForObject(anyString(), eq(Boolean.class), eq(RUNTIME), any(), eq(1800)))
                .thenReturn(true, (Boolean) null);

        assertThat(repository.listIdleHotConversations(RUNTIME, NOW, 5)).containsExactly(CONVERSATION);
        assertThat(repository.hasActiveSince(RUNTIME, NOW)).isTrue();
        assertThat(repository.hasActiveSince(RUNTIME, NOW)).isFalse();
        assertThat(repository.hasConversationInsideIdleWindow(RUNTIME, 1800, NOW)).isTrue();
        assertThat(repository.hasConversationInsideIdleWindow(RUNTIME, 1800, NOW)).isFalse();
        assertThatThrownBy(() -> repository.listIdleHotConversations(RUNTIME, NOW, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> repository.hasConversationInsideIdleWindow(RUNTIME, 10, NOW))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static ResultSet row(String state, String replica, String endpoint, boolean stickyAt) throws Exception {
        ResultSet rs = mock(ResultSet.class);
        when(rs.getObject("conversation_id", UUID.class)).thenReturn(CONVERSATION);
        when(rs.getString("reclaim_state")).thenReturn(state);
        when(rs.getString("sticky_replica_id")).thenReturn(replica);
        when(rs.getString("sticky_endpoint")).thenReturn(endpoint);
        when(rs.getObject("sticky_updated_at", OffsetDateTime.class))
                .thenReturn(stickyAt ? OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC) : null);
        when(rs.getInt("idle_ttl_seconds")).thenReturn(0);
        when(rs.wasNull()).thenReturn(true);
        when(rs.getObject("updated_at", OffsetDateTime.class))
                .thenReturn(OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC));
        return rs;
    }
}
