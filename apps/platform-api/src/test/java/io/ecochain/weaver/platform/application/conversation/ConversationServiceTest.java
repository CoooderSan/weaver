package io.ecochain.weaver.platform.application.conversation;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.application.ControlPlaneService;
import io.ecochain.weaver.platform.application.pool.PoolReclaimService;
import io.ecochain.weaver.platform.application.security.Authorizer;
import io.ecochain.weaver.platform.application.security.IdentityProvider;
import io.ecochain.weaver.platform.domain.model.Conversation;
import io.ecochain.weaver.platform.domain.model.ConversationStatus;
import io.ecochain.weaver.platform.domain.model.ConversationTurn;
import io.ecochain.weaver.platform.domain.model.ConversationTurnState;
import io.ecochain.weaver.platform.domain.model.DeploymentRevision;
import io.ecochain.weaver.platform.domain.model.Run;
import io.ecochain.weaver.platform.domain.model.RunStatus;
import io.ecochain.weaver.platform.domain.model.ConversationReclaimState;
import io.ecochain.weaver.platform.domain.model.IdleTtlSource;
import io.ecochain.weaver.platform.domain.model.RuntimePoolState;
import io.ecochain.weaver.platform.domain.repository.ConversationPoolStateRepository;
import io.ecochain.weaver.platform.domain.repository.ConversationRepository;
import io.ecochain.weaver.platform.domain.repository.PlatformRepository;
import io.ecochain.weaver.platform.domain.repository.RunRepository;
import io.ecochain.weaver.platform.domain.repository.RuntimePoolWorkloadRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConversationServiceTest {
    private static final Instant NOW = Instant.parse("2026-10-20T00:00:00Z");
    private static final UUID DEPLOYMENT = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID REVISION = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID AGENT_VERSION = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final UUID RUNTIME = UUID.fromString("44444444-4444-4444-4444-444444444444");
    private static final UUID CONVERSATION = UUID.fromString("55555555-5555-5555-5555-555555555555");
    private static final UUID NEW_CONVERSATION = UUID.fromString("66666666-6666-6666-6666-666666666666");
    private static final UUID RUN = UUID.fromString("77777777-7777-7777-7777-777777777777");
    private static final UUID TURN = UUID.fromString("88888888-8888-8888-8888-888888888888");

    private final ConversationRepository conversations = mock(ConversationRepository.class);
    private final PlatformRepository platform = mock(PlatformRepository.class);
    private final ControlPlaneService controlPlane = mock(ControlPlaneService.class);
    private final PoolReclaimService poolReclaim = mock(PoolReclaimService.class);
    private final ConversationPoolStateRepository poolStates = mock(ConversationPoolStateRepository.class);
    private final RuntimePoolWorkloadRepository workloads = mock(RuntimePoolWorkloadRepository.class);
    private final Authorizer authorizer = mock(Authorizer.class);
    private final IdentityProvider identities = mock(IdentityProvider.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);

    private ConversationService service;

    @BeforeEach
    void setUp() {
        when(identities.currentIdentity()).thenReturn(
                new io.ecochain.weaver.platform.application.security.UserIdentity("tester", java.util.Set.of("platform-user")));
        when(platform.findActiveRevision(DEPLOYMENT)).thenReturn(Optional.of(
                new DeploymentRevision(REVISION, DEPLOYMENT, 1, AGENT_VERSION, RUNTIME, "{}", NOW)));
        when(poolStates.getOrDefault(any())).thenReturn(new ConversationPoolStateRepository.Snapshot(
                CONVERSATION, ConversationReclaimState.HOT, null, null, null, null, NOW));
        when(workloads.findByRuntimeId(RUNTIME)).thenReturn(Optional.of(
                new RuntimePoolWorkloadRepository.Workload(
                        RUNTIME, "weaver", "pi-durable-host", "pi-durable-host", 2,
                        RuntimePoolState.WARM, 1800, NOW)));
        PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
        when(transactions.getTransaction(any(TransactionDefinition.class)))
                .thenReturn(mock(TransactionStatus.class));
        service = new ConversationService(conversations, platform, controlPlane, poolReclaim, poolStates, workloads,
                authorizer, identities, new ObjectMapper(), Clock.fixed(NOW, ZoneOffset.UTC),
                () -> NEW_CONVERSATION, transactions, events);
    }

    @Test
    void createFreezesActiveRevisionAndReplaysTheSameConversation() {
        Conversation stored = conversation(ConversationStatus.ACTIVE);
        when(conversations.createIfAbsent(any()))
                .thenReturn(new ConversationRepository.CreateResult(stored, HASH, true));

        var created = service.create("{\"deploymentId\":\"" + DEPLOYMENT + "\"}", "k1");

        assertThat(created.get("id").asText()).isEqualTo(CONVERSATION.toString());
        assertThat(created.get("deploymentRevisionId").asText()).isEqualTo(REVISION.toString());
        assertThat(created.get("agentVersionId").asText()).isEqualTo(AGENT_VERSION.toString());
        assertThat(created.get("status").asText()).isEqualTo("ACTIVE");
        assertThat(created.get("idleTtlSeconds").asInt()).isEqualTo(1800);
        assertThat(created.get("idleTtlSource").asText()).isEqualTo(IdleTtlSource.WORKLOAD.name());
        verify(poolStates, never()).setIdleTtlSeconds(any(), anyInt(), any());
    }

    @Test
    void createPersistsInvokeIdleTtlOverrideAndProjectsSource() {
        Conversation stored = conversation(ConversationStatus.ACTIVE);
        when(conversations.createIfAbsent(any()))
                .thenReturn(new ConversationRepository.CreateResult(stored, "sha256:" + "b".repeat(64), true));
        when(poolStates.getOrDefault(CONVERSATION)).thenReturn(new ConversationPoolStateRepository.Snapshot(
                CONVERSATION, ConversationReclaimState.HOT, null, null, null, 120, NOW));

        var created = service.create(
                "{\"deploymentId\":\"" + DEPLOYMENT + "\",\"idleTtlSeconds\":120}", "k-ttl");

        assertThat(created.get("idleTtlSeconds").asInt()).isEqualTo(120);
        assertThat(created.get("idleTtlSource").asText()).isEqualTo(IdleTtlSource.INVOKE.name());
        verify(poolStates).setIdleTtlSeconds(CONVERSATION, 120, NOW);
    }

    @Test
    void createRejectsOutOfRangeIdleTtlSeconds() {
        assertThatThrownBy(() -> service.create(
                "{\"deploymentId\":\"" + DEPLOYMENT + "\",\"idleTtlSeconds\":10}", "k-bad"))
                .isInstanceOf(ConversationException.class)
                .extracting(failure -> ((ConversationException) failure).kind())
                .isEqualTo(ConversationException.Kind.INVALID_REQUEST);
        verify(conversations, never()).createIfAbsent(any());
    }

    @Test
    void createReplayWithDifferentBodyIsAnIdempotencyConflict() {
        Conversation stored = conversation(ConversationStatus.ACTIVE);
        when(conversations.createIfAbsent(any()))
                .thenReturn(new ConversationRepository.CreateResult(stored, "sha256:" + "0".repeat(64), false));

        assertThatThrownBy(() -> service.create("{\"deploymentId\":\"" + DEPLOYMENT + "\"}", "k1"))
                .isInstanceOf(ConversationException.class)
                .extracting(failure -> ((ConversationException) failure).kind())
                .isEqualTo(ConversationException.Kind.IDEMPOTENCY_CONFLICT);
    }

    @Test
    void createFailsClosedWhenDeploymentHasNoActiveRevision() {
        when(platform.findActiveRevision(DEPLOYMENT)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.create("{\"deploymentId\":\"" + DEPLOYMENT + "\"}", "k1"))
                .isInstanceOf(ConversationException.class)
                .extracting(failure -> ((ConversationException) failure).kind())
                .isEqualTo(ConversationException.Kind.NOT_FOUND);
    }

    @Test
    void submitTurnCreatesOneRunAndBindsConversationLineage() {
        when(conversations.findById(CONVERSATION)).thenReturn(Optional.of(conversation(ConversationStatus.ACTIVE)));
        when(conversations.lockById(CONVERSATION)).thenReturn(Optional.of(conversation(ConversationStatus.ACTIVE)));
        when(conversations.findTurnByRequest(CONVERSATION, "r1")).thenReturn(Optional.empty());
        when(conversations.hasActiveTurn(CONVERSATION)).thenReturn(false);
        when(conversations.nextTurnSeq(CONVERSATION)).thenReturn(1L);
        when(controlPlane.createRun(eq(DEPLOYMENT), any(), eq("conversation:" + CONVERSATION + ":r1")))
                .thenReturn(new RunRepository.CreationResult(run(), true));
        when(conversations.insertTurn(any(), eq(CONVERSATION), eq(1L), eq(RUN), eq("r1"), anyString(), any()))
                .thenReturn(new ConversationTurn(TURN, CONVERSATION, 1, RUN, "r1", ConversationTurnState.QUEUED, NOW));

        var turn = service.submitTurn(CONVERSATION, "{\"input\":{\"message\":\"hi\"}}", "r1");

        assertThat(turn.get("seq").asLong()).isEqualTo(1);
        assertThat(turn.get("runId").asText()).isEqualTo(RUN.toString());
        assertThat(turn.get("state").asText()).isEqualTo("QUEUED");
        // B1：warm 在短写事务之前；顺序上 ensureWarm 必然被调用
        verify(poolReclaim).ensureWarmForConversation(RUNTIME, CONVERSATION);
        verify(conversations).bindRunConversation(RUN, CONVERSATION, 1);
        verify(conversations).touch(CONVERSATION, ConversationStatus.ACTIVE, NOW);
    }

    @Test
    void submitTurnRejectsWhileAnotherTurnIsActive() {
        when(conversations.findById(CONVERSATION)).thenReturn(Optional.of(conversation(ConversationStatus.ACTIVE)));
        when(conversations.lockById(CONVERSATION)).thenReturn(Optional.of(conversation(ConversationStatus.ACTIVE)));
        when(conversations.findTurnByRequest(CONVERSATION, "r2")).thenReturn(Optional.empty());
        when(conversations.hasActiveTurn(CONVERSATION)).thenReturn(true);

        assertThatThrownBy(() -> service.submitTurn(CONVERSATION, "{\"input\":{}}", "r2"))
                .isInstanceOf(ConversationException.class)
                .extracting(failure -> ((ConversationException) failure).kind())
                .isEqualTo(ConversationException.Kind.BUSY);
        verify(poolReclaim).ensureWarmForConversation(RUNTIME, CONVERSATION);
        verify(controlPlane, never()).createRun(any(), any(), anyString());
    }

    @Test
    void submitTurnRejectsClosedConversation() {
        when(conversations.findById(CONVERSATION)).thenReturn(Optional.of(conversation(ConversationStatus.CLOSED)));

        assertThatThrownBy(() -> service.submitTurn(CONVERSATION, "{\"input\":{}}", "r3"))
                .isInstanceOf(ConversationException.class)
                .extracting(failure -> ((ConversationException) failure).kind())
                .isEqualTo(ConversationException.Kind.CLOSED);
        verify(poolReclaim, never()).ensureWarmForConversation(any(), any());
    }

    @Test
    void submitTurnReplaysTheSameRequestIdWithoutCreatingASecondRun() {
        ConversationTurn existing = new ConversationTurn(TURN, CONVERSATION, 1, RUN, "r1",
                ConversationTurnState.DONE, NOW);
        String requestHash = hashOfRequest();
        when(conversations.findById(CONVERSATION)).thenReturn(Optional.of(conversation(ConversationStatus.ACTIVE)));
        when(conversations.lockById(CONVERSATION)).thenReturn(Optional.of(conversation(ConversationStatus.ACTIVE)));
        when(conversations.findTurnByRequest(CONVERSATION, "r1"))
                .thenReturn(Optional.of(new ConversationRepository.TurnLookup(existing, requestHash)));

        var replay = service.submitTurn(CONVERSATION, "{\"input\":{\"message\":\"hi\"}}", "r1");

        assertThat(replay.get("id").asText()).isEqualTo(TURN.toString());
        verify(controlPlane, never()).createRun(any(), any(), anyString());
    }

    @Test
    void submitTurnReplayWithDifferentInputIsAnIdempotencyConflict() {
        ConversationTurn existing = new ConversationTurn(TURN, CONVERSATION, 1, RUN, "r1",
                ConversationTurnState.DONE, NOW);
        when(conversations.findById(CONVERSATION)).thenReturn(Optional.of(conversation(ConversationStatus.ACTIVE)));
        when(conversations.lockById(CONVERSATION)).thenReturn(Optional.of(conversation(ConversationStatus.ACTIVE)));
        when(conversations.findTurnByRequest(CONVERSATION, "r1"))
                .thenReturn(Optional.of(new ConversationRepository.TurnLookup(existing, "sha256:" + "0".repeat(64))));

        assertThatThrownBy(() -> service.submitTurn(CONVERSATION, "{\"input\":{\"message\":\"hi\"}}", "r1"))
                .isInstanceOf(ConversationException.class)
                .extracting(failure -> ((ConversationException) failure).kind())
                .isEqualTo(ConversationException.Kind.IDEMPOTENCY_CONFLICT);
    }

    @Test
    void closeIsIdempotentAndStopsFurtherTurns() {
        Conversation closed = conversation(ConversationStatus.CLOSED);
        when(conversations.lockById(CONVERSATION)).thenReturn(Optional.of(closed));

        var result = service.close(CONVERSATION);

        assertThat(result.get("status").asText()).isEqualTo("CLOSED");
        verify(conversations, never()).touch(any(), any(), any());
        verify(events, never()).publishEvent(any());
    }

    @Test
    void closePublishesConversationClosedAfterTouch() {
        when(conversations.lockById(CONVERSATION)).thenReturn(Optional.of(conversation(ConversationStatus.ACTIVE)));

        var result = service.close(CONVERSATION);

        assertThat(result.get("status").asText()).isEqualTo("CLOSED");
        verify(conversations).touch(CONVERSATION, ConversationStatus.CLOSED, NOW);
        verify(events).publishEvent(new ConversationClosed(CONVERSATION));
    }

    @Test
    void eventsProjectPayloadAndDefaultToTheBeginning() {
        when(conversations.findById(CONVERSATION)).thenReturn(Optional.of(conversation(ConversationStatus.ACTIVE)));
        when(conversations.listEvents(CONVERSATION, 0, -1, ConversationService.EVENT_PAGE_SIZE))
                .thenReturn(java.util.List.of(
                        new ConversationRepository.ConversationEvent(1, RUN, 0, "run.started", NOW,
                                "{\"status\":\"running\"}")));

        var page = service.events(CONVERSATION, null);

        assertThat(page.get("items")).hasSize(1);
        assertThat(page.get("items").get(0).get("turnSeq").asLong()).isEqualTo(1);
        assertThat(page.get("items").get(0).get("type").asText()).isEqualTo("run.started");
        assertThat(page.get("items").get(0).get("payload").get("status").asText()).isEqualTo("running");
        assertThat(page.get("nextCursor").isNull()).isTrue();
    }

    @Test
    void eventsAcceptAnOpaquePositionAndRejectMalformedOnes() {
        when(conversations.findById(CONVERSATION)).thenReturn(Optional.of(conversation(ConversationStatus.ACTIVE)));
        when(conversations.listEvents(CONVERSATION, 2, 7, ConversationService.EVENT_PAGE_SIZE))
                .thenReturn(java.util.List.of());

        assertThat(service.events(CONVERSATION, "2:7").get("items")).isEmpty();
        for (String bad : new String[]{"x", "1:2:3", "-1:0", "1:-2"}) {
            assertThatThrownBy(() -> service.events(CONVERSATION, bad))
                    .isInstanceOf(ConversationException.class)
                    .extracting(failure -> ((ConversationException) failure).kind())
                    .isEqualTo(ConversationException.Kind.INVALID_REQUEST);
        }
    }

    @Test
    void eventsRequireAnExistingConversation() {
        when(conversations.findById(CONVERSATION)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.events(CONVERSATION, null))
                .isInstanceOf(ConversationException.class)
                .extracting(failure -> ((ConversationException) failure).kind())
                .isEqualTo(ConversationException.Kind.NOT_FOUND);
    }

    @Test
    void getProjectsAnExistingConversationAndRejectsAMissingOne() {
        when(conversations.findById(CONVERSATION)).thenReturn(Optional.of(conversation(ConversationStatus.ACTIVE)));
        assertThat(service.get(CONVERSATION).get("id").asText()).isEqualTo(CONVERSATION.toString());

        when(conversations.findById(CONVERSATION)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.get(CONVERSATION))
                .isInstanceOf(ConversationException.class)
                .extracting(failure -> ((ConversationException) failure).kind())
                .isEqualTo(ConversationException.Kind.NOT_FOUND);
    }

    @Test
    void turnsListsAdmittedTurnsAndRequiresTheConversation() {
        when(conversations.findById(CONVERSATION)).thenReturn(Optional.of(conversation(ConversationStatus.ACTIVE)));
        when(conversations.listTurns(CONVERSATION)).thenReturn(java.util.List.of(
                new ConversationTurn(TURN, CONVERSATION, 1, RUN, "r1", ConversationTurnState.QUEUED, NOW)));

        var body = service.turns(CONVERSATION);
        assertThat(body.get("items")).hasSize(1);
        assertThat(body.get("items").get(0).get("seq").asLong()).isEqualTo(1);

        when(conversations.findById(CONVERSATION)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.turns(CONVERSATION))
                .isInstanceOf(ConversationException.class)
                .extracting(failure -> ((ConversationException) failure).kind())
                .isEqualTo(ConversationException.Kind.NOT_FOUND);
    }

    @Test
    void eventsExposeTheNextCursorOnlyWhenThePageIsFull() {
        when(conversations.findById(CONVERSATION)).thenReturn(Optional.of(conversation(ConversationStatus.ACTIVE)));
        java.util.List<ConversationRepository.ConversationEvent> fullPage = new java.util.ArrayList<>();
        for (int index = 0; index < ConversationService.EVENT_PAGE_SIZE; index++) {
            fullPage.add(new ConversationRepository.ConversationEvent(1, RUN, index, "run.started", NOW, "{}"));
        }
        when(conversations.listEvents(CONVERSATION, 0, -1, ConversationService.EVENT_PAGE_SIZE)).thenReturn(fullPage);

        var page = service.events(CONVERSATION, null);
        assertThat(page.get("nextCursor").asText()).isEqualTo("1:" + (ConversationService.EVENT_PAGE_SIZE - 1));
    }

    @Test
    void eventsFallBackToAnEmptyPayloadWhenTheStoredJsonIsBroken() {
        when(conversations.findById(CONVERSATION)).thenReturn(Optional.of(conversation(ConversationStatus.ACTIVE)));
        when(conversations.listEvents(CONVERSATION, 0, -1, ConversationService.EVENT_PAGE_SIZE))
                .thenReturn(java.util.List.of(
                        new ConversationRepository.ConversationEvent(1, RUN, 0, "run.started", NOW, "{not json")));

        var page = service.events(CONVERSATION, null);
        assertThat(page.get("items").get(0).get("payload").isObject()).isTrue();
        assertThat(page.get("items").get(0).get("payload").size()).isZero();
    }

    @Test
    void closeIsIdempotentAndMarksAnActiveConversationClosed() {
        when(conversations.lockById(CONVERSATION)).thenReturn(Optional.of(conversation(ConversationStatus.CLOSED)));
        assertThat(service.close(CONVERSATION).get("status").asText()).isEqualTo("CLOSED");

        when(conversations.lockById(CONVERSATION)).thenReturn(Optional.of(conversation(ConversationStatus.ACTIVE)));
        assertThat(service.close(CONVERSATION).get("status").asText()).isEqualTo("CLOSED");
        org.mockito.Mockito.verify(conversations).touch(CONVERSATION, ConversationStatus.CLOSED, NOW);
    }

    @Test
    void closeRejectsAMissingConversation() {
        when(conversations.lockById(CONVERSATION)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.close(CONVERSATION))
                .isInstanceOf(ConversationException.class)
                .extracting(failure -> ((ConversationException) failure).kind())
                .isEqualTo(ConversationException.Kind.NOT_FOUND);
    }

    private Conversation conversation(ConversationStatus status) {
        return new Conversation(CONVERSATION, DEPLOYMENT, REVISION, AGENT_VERSION, RUNTIME, status, NOW, NOW);
    }

    private Run run() {
        return new Run(RUN, REVISION, AGENT_VERSION, RUNTIME, "{}", RunStatus.QUEUED, null, 0, NOW, NOW);
    }

    private static final String HASH = "sha256:" + "a".repeat(64);

    private String hashOfRequest() {
        var mapper = new ObjectMapper();
        var node = mapper.createObjectNode().put("conversationId", CONVERSATION.toString());
        node.set("input", mapper.createObjectNode().put("message", "hi"));
        return io.ecochain.weaver.platform.application.publication.WeaverCanonicalJson.digest(node);
    }
}
