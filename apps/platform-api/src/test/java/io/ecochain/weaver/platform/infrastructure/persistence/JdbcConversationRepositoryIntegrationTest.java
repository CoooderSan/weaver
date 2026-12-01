package io.ecochain.weaver.platform.infrastructure.persistence;

import io.ecochain.weaver.platform.domain.model.Conversation;
import io.ecochain.weaver.platform.domain.model.ConversationStatus;
import io.ecochain.weaver.platform.domain.model.ConversationTurn;
import io.ecochain.weaver.platform.domain.model.ConversationTurnState;
import io.ecochain.weaver.platform.domain.repository.ConversationRepository;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import io.ecochain.weaver.platform.support.PostgresTestSupport;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class JdbcConversationRepositoryIntegrationTest {
    private static final Instant NOW = Instant.parse("2026-10-20T00:00:00Z");
    /** Postgres JDBC cannot infer java.time.Instant; bind an explicit offset date-time. */
    private static final OffsetDateTime NOW_TS = OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC);
    private static final String HASH = "sha256:" + "a".repeat(64);
    /** platform_run.request_hash is VARCHAR(64) while conversation.request_hash is VARCHAR(71). */
    private static final String RUN_HASH = "b".repeat(64);

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        PostgresTestSupport.register(registry);
    }

    @BeforeAll
    static void requireDatabase() {
        Assumptions.assumeTrue(PostgresTestSupport.available(),
                "needs a Docker daemon or WEAVER_TEST_PG_URL");
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired ConversationRepository repository;

    private UUID deploymentId;
    private UUID revisionId;
    private UUID agentVersionId;
    private UUID runtimeId;

    @BeforeEach
    void fixtures() {
        // Children first: results/events/turns -> run -> conversation. The result row is written by
        // other suites that share this database, so it must go before the run it belongs to.
        jdbc.update("DELETE FROM conversation_turn");
        jdbc.update("DELETE FROM run_event");
        jdbc.update("DELETE FROM run_result");
        jdbc.update("DELETE FROM platform_run");
        jdbc.update("DELETE FROM conversation");
        // deployment.active_revision_id and deployment_revision.deployment_id are mutually referential.
        jdbc.update("UPDATE deployment SET active_revision_id = NULL WHERE name LIKE 'conv-%'");
        jdbc.update("DELETE FROM deployment_revision WHERE deployment_id IN (SELECT id FROM deployment WHERE name LIKE 'conv-%')");
        jdbc.update("DELETE FROM deployment WHERE name LIKE 'conv-%'");
        // agent_version is protected by an immutability trigger, so fixtures use unique names
        // and are never deleted.
        jdbc.update("DELETE FROM runtime_registration WHERE name LIKE 'conv-%'");

        deploymentId = UUID.randomUUID();
        revisionId = UUID.randomUUID();
        agentVersionId = UUID.randomUUID();
        runtimeId = UUID.randomUUID();
        UUID agentId = UUID.randomUUID();

        jdbc.update("INSERT INTO agent_definition(id,name,description,owner_id,created_at,updated_at) VALUES (?,?,?,?,?,?)",
                agentId, "conv-agent-" + agentId, "d", "tester", NOW_TS, NOW_TS);
        jdbc.update("""
                INSERT INTO agent_version(id,agent_id,version,artifact_uri,digest,manifest,created_at)
                VALUES (?,?,?,?,?,?::jsonb,?)
                """, agentVersionId, agentId, "v1", "file:///artifact", "sha256:" + "b".repeat(64), "{}", NOW_TS);
        jdbc.update("""
                INSERT INTO runtime_registration(id,name,adapter_version,endpoint,capabilities,studio_metadata,
                                                 health,created_at,updated_at)
                VALUES (?,?,?,?,?::jsonb,?::jsonb,'unknown',?,?)
                """, runtimeId, "conv-runtime-" + runtimeId, "1.0.2", "http://127.0.0.1:8092", "[]", "{}", NOW_TS, NOW_TS);
        jdbc.update("INSERT INTO deployment(id,name,created_at,updated_at) VALUES (?,?,?,?)",
                deploymentId, "conv-deployment-" + deploymentId, NOW_TS, NOW_TS);
        jdbc.update("""
                INSERT INTO deployment_revision(id,deployment_id,revision,agent_version_id,runtime_id,configuration,created_at)
                VALUES (?,?,?,?,?,?::jsonb,?)
                """, revisionId, deploymentId, 1, agentVersionId, runtimeId, "{}", NOW_TS);
        jdbc.update("UPDATE deployment SET active_revision_id=? WHERE id=?", revisionId, deploymentId);
    }

    @Test
    void createIsIdempotentPerPrincipalAndKey() {
        UUID first = UUID.randomUUID();
        var created = repository.createIfAbsent(new ConversationRepository.NewConversation(first, deploymentId, revisionId, agentVersionId, runtimeId, "tester", "k1", HASH, NOW));
        assertThat(created.created()).isTrue();
        assertThat(created.conversation().id()).isEqualTo(first);
        assertThat(created.conversation().deploymentRevisionId()).isEqualTo(revisionId);

        UUID second = UUID.randomUUID();
        var replay = repository.createIfAbsent(new ConversationRepository.NewConversation(second, deploymentId, revisionId, agentVersionId, runtimeId, "tester", "k1", HASH, NOW));
        assertThat(replay.created()).isFalse();
        assertThat(replay.conversation().id()).isEqualTo(first);
        assertThat(replay.requestHash()).isEqualTo(HASH);
    }

    @Test
    void turnsKeepMonotonicSequenceAndProjectStateFromTheRun() {
        Conversation conversation = create("c-turn");
        UUID run1 = insertRun("run-1", "QUEUED");
        repository.bindRunConversation(run1, conversation.id(), 1);
        repository.insertTurn(UUID.randomUUID(), conversation.id(), 1, run1, "r1", HASH, NOW);

        UUID run2 = insertRun("run-2", "RUNNING");
        repository.bindRunConversation(run2, conversation.id(), 2);
        repository.insertTurn(UUID.randomUUID(), conversation.id(), 2, run2, "r2", HASH, NOW);

        assertThat(repository.nextTurnSeq(conversation.id())).isEqualTo(3);
        List<ConversationTurn> turns = repository.listTurns(conversation.id());
        assertThat(turns).extracting(ConversationTurn::seq).containsExactly(1L, 2L);
        assertThat(turns).extracting(ConversationTurn::state)
                .containsExactly(ConversationTurnState.QUEUED, ConversationTurnState.RUNNING);
        assertThat(repository.findConversationIdByRunId(run1)).contains(conversation.id());
        assertThat(jdbc.queryForObject("SELECT conversation_id FROM platform_run WHERE id=?",
                UUID.class, run1)).isEqualTo(conversation.id());
    }

    @Test
    void activeTurnIsDetectedOnlyWhileTheRunIsNonTerminal() {
        Conversation conversation = create("c-active");
        UUID run = insertRun("run-active", "RUNNING");
        repository.insertTurn(UUID.randomUUID(), conversation.id(), 1, run, "r1", HASH, NOW);
        assertThat(repository.hasActiveTurn(conversation.id())).isTrue();

        jdbc.update("UPDATE platform_run SET status='SUCCEEDED' WHERE id=?", run);
        assertThat(repository.hasActiveTurn(conversation.id())).isFalse();
        assertThat(repository.listTurns(conversation.id()).get(0).state())
                .isEqualTo(ConversationTurnState.DONE);
    }

    @Test
    void closingAConversationIsPersistedAndObservable() {
        Conversation conversation = create("c-close");
        repository.touch(conversation.id(), ConversationStatus.CLOSED, NOW.plusSeconds(60));

        Conversation stored = repository.findById(conversation.id()).orElseThrow();
        assertThat(stored.status()).isEqualTo(ConversationStatus.CLOSED);
        assertThat(stored.lastActiveAt()).isAfter(conversation.lastActiveAt());
    }

    @Test
    void eventsAreOrderedByTurnAndCursorAndSupportAnOpaquePosition() {
        Conversation conversation = create("c-events");
        UUID run1 = insertRun("run-e1", "SUCCEEDED");
        UUID run2 = insertRun("run-e2", "RUNNING");
        repository.insertTurn(UUID.randomUUID(), conversation.id(), 1, run1, "r1", HASH, NOW);
        repository.insertTurn(UUID.randomUUID(), conversation.id(), 2, run2, "r2", HASH, NOW);
        insertEvent(run1, 0, "run.started");
        insertEvent(run1, 1, "run.completed");
        insertEvent(run2, 0, "run.started");

        var all = repository.listEvents(conversation.id(), 0, -1, 100).stream()
                .map(ConversationEventView::new).toList();
        assertThat(all).extracting(ConversationEventView::turnSeq).containsExactly(1L, 1L, 2L);
        assertThat(all).extracting(ConversationEventView::type)
                .containsExactly("run.started", "run.completed", "run.started");

        var afterTurnOne = repository.listEvents(conversation.id(), 1, 0, 100).stream()
                .map(ConversationEventView::new).toList();
        assertThat(afterTurnOne).extracting(ConversationEventView::turnSeq).containsExactly(1L, 2L);
        assertThat(afterTurnOne.get(0).cursor()).isEqualTo(1);
    }

    private record ConversationEventView(long turnSeq, long cursor, String type) {
        ConversationEventView(io.ecochain.weaver.platform.domain.repository.ConversationRepository.ConversationEvent event) {
            this(event.turnSeq(), event.cursor(), event.type());
        }
    }

    private void insertEvent(UUID runId, long cursor, String type) {
        jdbc.update("""
                INSERT INTO run_event(run_id,session_id,cursor,event_type,payload,occurred_at)
                VALUES (?,?,?,?,?::jsonb,?)
                """, runId, "session-" + runId, cursor, type, "{\"type\":\"" + type + "\"}", NOW_TS);
    }

    private Conversation create(String name) {
        return repository.createIfAbsent(new ConversationRepository.NewConversation(
                UUID.randomUUID(), deploymentId, revisionId, agentVersionId, runtimeId,
                "tester", name, HASH, NOW)).conversation();
    }

    private UUID insertRun(String scope, String status) {
        UUID runId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO platform_run(id,deployment_revision_id,agent_version_id,runtime_id,status,input,
                                          idempotency_scope,idempotency_key,request_hash,state_version,
                                          fencing_token,created_at,updated_at)
                VALUES (?,?,?,?,?,?::jsonb,?,?,?,0,0,?,?)
                """, runId, revisionId, agentVersionId, runtimeId, status, "{}", scope, scope, RUN_HASH, NOW_TS, NOW_TS);
        return runId;
    }
}
