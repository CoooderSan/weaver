package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import io.ecochain.weaver.platform.domain.model.Conversation;
import io.ecochain.weaver.platform.domain.model.ConversationStatus;
import io.ecochain.weaver.platform.domain.model.ConversationTurn;
import io.ecochain.weaver.platform.domain.model.ConversationTurnState;
import io.ecochain.weaver.platform.domain.repository.ConversationRepository;
import io.ecochain.weaver.platform.domain.repository.ConversationRepository.NewConversation;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.ResultSet;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit coverage for the conversation SQL adapter: statement shape, argument binding and
 * row mapping. Real SQL behaviour is proven by JdbcConversationRepositoryIntegrationTest
 * against Postgres; this keeps the adapter covered where no database is available.
 */
class JdbcConversationRepositoryTest {
    private static final Instant NOW = Instant.parse("2026-10-20T00:00:00Z");
    private static final UUID CONVERSATION = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID DEPLOYMENT = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID REVISION = UUID.fromString("33333333-3333-4333-8333-333333333333");
    private static final UUID AGENT_VERSION = UUID.fromString("44444444-4444-4444-8444-444444444444");
    private static final UUID RUNTIME = UUID.fromString("55555555-5555-4555-8555-555555555555");
    private static final UUID RUN = UUID.fromString("66666666-6666-4666-8666-666666666666");
    private static final String HASH = "sha256:" + "a".repeat(64);

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final JdbcConversationRepository repository = new JdbcConversationRepository(jdbc);
    private final NewConversation request = new NewConversation(CONVERSATION, DEPLOYMENT, REVISION,
            AGENT_VERSION, RUNTIME, "tester", "k1", HASH, NOW);

    @Test
    @SuppressWarnings("unchecked")
    void createInsertsAndReturnsTheStoredRow() throws Exception {
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
        stubQuery(conversationRow());

        ConversationRepository.CreateResult result = repository.createIfAbsent(request);

        assertThat(result.created()).isTrue();
        assertThat(result.conversation().id()).isEqualTo(CONVERSATION);
        assertThat(result.requestHash()).isEqualTo(HASH);
    }

    @Test
    @SuppressWarnings("unchecked")
    void createOnConflictReturnsTheReplayedRowAsNotCreated() throws Exception {
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(0);
        stubQuery(conversationRow());

        ConversationRepository.CreateResult result = repository.createIfAbsent(request);

        assertThat(result.created()).isFalse();
        assertThat(result.conversation().id()).isEqualTo(CONVERSATION);
    }

    @Test
    @SuppressWarnings("unchecked")
    void createFailsLoudlyWhenTheReplayRowDisappears() {
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(0);
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenReturn(List.of());

        assertThat(org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> repository.createIfAbsent(request)).getMessage())
                .contains("replay is missing");
    }

    @Test
    @SuppressWarnings("unchecked")
    void findAndLockReturnTheMappedConversation() throws Exception {
        stubQuery(conversationRow());

        assertThat(repository.findById(CONVERSATION)).map(Conversation::status).contains(ConversationStatus.ACTIVE);
        assertThat(repository.lockById(CONVERSATION)).isPresent();
    }

    @Test
    @SuppressWarnings("unchecked")
    void findAndLockAreEmptyWhenNoRowMatches() {
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenReturn(List.of());
        assertThat(repository.findById(CONVERSATION)).isEmpty();
        assertThat(repository.lockById(CONVERSATION)).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void turnLookupMapsStateAndRequestHash() throws Exception {
        stubQuery(turnRow());

        Optional<ConversationRepository.TurnLookup> found = repository.findTurnByRequest(CONVERSATION, "r1");
        assertThat(found).isPresent();
        assertThat(found.get().requestHash()).isEqualTo(HASH);
        assertThat(found.get().turn().state()).isEqualTo(ConversationTurnState.QUEUED);
    }

    @Test
    void activeTurnAndNextSeqReadTheDatabaseVerdict() {
        when(jdbc.queryForObject(anyString(), eq(Boolean.class), eq(CONVERSATION))).thenReturn(true, (Boolean) null);
        assertThat(repository.hasActiveTurn(CONVERSATION)).isTrue();
        assertThat(repository.hasActiveTurn(CONVERSATION)).isFalse();

        when(jdbc.queryForObject(anyString(), eq(Long.class), eq(CONVERSATION))).thenReturn(7L, (Long) null);
        assertThat(repository.nextTurnSeq(CONVERSATION)).isEqualTo(7L);
        assertThat(repository.nextTurnSeq(CONVERSATION)).isEqualTo(1L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void insertTurnReturnsTheNewTurnOrTheRacingOne() throws Exception {
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
        ConversationTurn inserted = repository.insertTurn(UUID.randomUUID(), CONVERSATION, 1, RUN, "r1", HASH, NOW);
        assertThat(inserted.seq()).isEqualTo(1);
        assertThat(inserted.state()).isEqualTo(ConversationTurnState.QUEUED);

        when(jdbc.update(anyString(), any(Object[].class))).thenThrow(new DuplicateKeyException("duplicate"));
        stubQuery(turnRow());
        assertThat(repository.insertTurn(UUID.randomUUID(), CONVERSATION, 1, RUN, "r1", HASH, NOW).seq()).isEqualTo(1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void listTurnsAndEventsMapEveryRow() throws Exception {
        stubQuery(turnRow());
        assertThat(repository.listTurns(CONVERSATION)).hasSize(1);

        ResultSet rows = mock(ResultSet.class);
        when(rows.getLong("turn_seq")).thenReturn(2L);
        when(rows.getObject("run_id", UUID.class)).thenReturn(RUN);
        when(rows.getLong("cursor")).thenReturn(5L);
        when(rows.getString("event_type")).thenReturn("run.started");
        when(rows.getObject("occurred_at", OffsetDateTime.class))
                .thenReturn(OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC));
        when(rows.getString("payload")).thenReturn("{}");
        stubQuery(rows);

        List<ConversationRepository.ConversationEvent> events = repository.listEvents(CONVERSATION, 0, -1, 10);
        assertThat(events).hasSize(1);
        assertThat(events.get(0).turnSeq()).isEqualTo(2L);
        assertThat(events.get(0).cursor()).isEqualTo(5L);
    }

    @Test
    void writesBindTheExpectedColumns() {
        repository.bindRunConversation(RUN, CONVERSATION, 3);
        verify(jdbc).update(anyString(), eq(CONVERSATION), eq(3L), eq(RUN));

        repository.touch(CONVERSATION, ConversationStatus.CLOSED, NOW);
        verify(jdbc).update(anyString(), eq("CLOSED"),
                eq(OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC)), eq(CONVERSATION));
    }

    @Test
    @SuppressWarnings("unchecked")
    void findConversationIdByRunIdReturnsTheBoundRow() {
        when(jdbc.query(anyString(), any(RowMapper.class), eq(RUN))).thenReturn(List.of(CONVERSATION));
        assertThat(repository.findConversationIdByRunId(RUN)).contains(CONVERSATION);

        when(jdbc.query(anyString(), any(RowMapper.class), eq(RUN))).thenReturn(List.of());
        assertThat(repository.findConversationIdByRunId(RUN)).isEmpty();
    }

    @SuppressWarnings("unchecked")
    private void stubQuery(ResultSet rows) {
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class)))
                .thenAnswer(invocation -> {
                    RowMapper<Object> mapper = invocation.getArgument(1);
                    return List.of(mapper.mapRow(rows, 0));
                });
    }

    private static ResultSet conversationRow() throws Exception {
        ResultSet rows = mock(ResultSet.class);
        when(rows.getObject("id", UUID.class)).thenReturn(CONVERSATION);
        when(rows.getObject("deployment_id", UUID.class)).thenReturn(DEPLOYMENT);
        when(rows.getObject("deployment_revision_id", UUID.class)).thenReturn(REVISION);
        when(rows.getObject("agent_version_id", UUID.class)).thenReturn(AGENT_VERSION);
        when(rows.getObject("runtime_id", UUID.class)).thenReturn(RUNTIME);
        when(rows.getString("status")).thenReturn("ACTIVE");
        when(rows.getString("create_hash")).thenReturn(HASH);
        when(rows.getObject("created_at", OffsetDateTime.class))
                .thenReturn(OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC));
        when(rows.getObject("last_active_at", OffsetDateTime.class))
                .thenReturn(OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC));
        return rows;
    }

    private static ResultSet turnRow() throws Exception {
        ResultSet rows = mock(ResultSet.class);
        when(rows.getObject("id", UUID.class)).thenReturn(UUID.randomUUID());
        when(rows.getObject("conversation_id", UUID.class)).thenReturn(CONVERSATION);
        when(rows.getLong("seq")).thenReturn(1L);
        when(rows.getObject("run_id", UUID.class)).thenReturn(RUN);
        when(rows.getString("request_id")).thenReturn("r1");
        when(rows.getString("request_hash")).thenReturn(HASH);
        when(rows.getString("status")).thenReturn("QUEUED");
        when(rows.getObject("created_at", OffsetDateTime.class))
                .thenReturn(OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC));
        return rows;
    }
}
