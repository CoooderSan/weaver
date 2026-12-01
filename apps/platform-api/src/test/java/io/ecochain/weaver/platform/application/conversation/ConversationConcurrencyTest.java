package io.ecochain.weaver.platform.application.conversation;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.application.ControlPlaneService;
import io.ecochain.weaver.platform.application.security.Authorizer;
import io.ecochain.weaver.platform.application.security.IdentityProvider;
import io.ecochain.weaver.platform.application.security.UserIdentity;
import io.ecochain.weaver.platform.domain.model.Conversation;
import io.ecochain.weaver.platform.domain.model.ConversationReclaimState;
import io.ecochain.weaver.platform.domain.model.ConversationStatus;
import io.ecochain.weaver.platform.domain.model.ConversationTurn;
import io.ecochain.weaver.platform.domain.model.ConversationTurnState;
import io.ecochain.weaver.platform.domain.model.DeploymentRevision;
import io.ecochain.weaver.platform.domain.model.Run;
import io.ecochain.weaver.platform.domain.model.RunStatus;
import io.ecochain.weaver.platform.domain.repository.ConversationPoolStateRepository;
import io.ecochain.weaver.platform.domain.repository.ConversationRepository;
import io.ecochain.weaver.platform.domain.repository.PlatformRepository;
import io.ecochain.weaver.platform.domain.repository.RunRepository;
import io.ecochain.weaver.platform.domain.repository.RuntimePoolWorkloadRepository;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Proves that one conversation admits exactly one in-flight turn when the
 * repository serializes submissions on the conversation row, as the JDBC
 * implementation does with {@code SELECT ... FOR UPDATE}.
 */
class ConversationConcurrencyTest {
    private static final Instant NOW = Instant.parse("2026-10-20T00:00:00Z");
    private static final UUID DEPLOYMENT = UUID.randomUUID();
    private static final UUID REVISION = UUID.randomUUID();
    private static final UUID AGENT_VERSION = UUID.randomUUID();
    private static final UUID RUNTIME = UUID.randomUUID();
    private static final UUID CONVERSATION = UUID.randomUUID();

    @Test
    void serializedSubmissionsAdmitExactlyOneRunAndRejectTheOtherAsBusy() throws Exception {
        SerializedRepository repository = new SerializedRepository();
        ControlPlaneService controlPlane = mock(ControlPlaneService.class);
        when(controlPlane.createRun(eq(DEPLOYMENT), any(), anyString())).thenAnswer(invocation ->
                new RunRepository.CreationResult(run(), true));
        Authorizer authorizer = mock(Authorizer.class);
        IdentityProvider identities = mock(IdentityProvider.class);
        when(identities.currentIdentity()).thenReturn(new UserIdentity("tester", Set.of("platform-user")));
        PlatformRepository platform = mock(PlatformRepository.class);
        when(platform.findActiveRevision(DEPLOYMENT)).thenReturn(Optional.of(
                new DeploymentRevision(REVISION, DEPLOYMENT, 1, AGENT_VERSION, RUNTIME, "{}", NOW)));
        PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
        when(transactions.getTransaction(any(TransactionDefinition.class)))
                .thenReturn(mock(TransactionStatus.class));
        ConversationPoolStateRepository poolStates = mock(ConversationPoolStateRepository.class);
        when(poolStates.getOrDefault(any())).thenReturn(new ConversationPoolStateRepository.Snapshot(
                CONVERSATION, ConversationReclaimState.HOT, null, null, null, null, NOW));
        RuntimePoolWorkloadRepository workloads = mock(RuntimePoolWorkloadRepository.class);
        ConversationService service = new ConversationService(repository, platform, controlPlane,
                mock(io.ecochain.weaver.platform.application.pool.PoolReclaimService.class),
                poolStates, workloads, authorizer, identities,
                new ObjectMapper(), Clock.fixed(NOW, ZoneOffset.UTC), UUID::randomUUID, transactions,
                mock(org.springframework.context.ApplicationEventPublisher.class));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<String> outcomes = java.util.Collections.synchronizedList(new ArrayList<>());
        CountDownLatch firstInFlight = new CountDownLatch(1);
        repository.onFirstLock = firstInFlight::countDown;

        var first = pool.submit(() -> submit(service, "r1", outcomes));
        firstInFlight.await(5, TimeUnit.SECONDS);
        var second = pool.submit(() -> submit(service, "r2", outcomes));
        first.get(10, TimeUnit.SECONDS);
        second.get(10, TimeUnit.SECONDS);
        pool.shutdownNow();

        assertThat(outcomes).containsExactlyInAnyOrder("ok", "busy");
        assertThat(repository.turns).hasSize(1);
        assertThat(repository.turns.get(0).seq()).isEqualTo(1);
    }

    private static void submit(ConversationService service, String requestId, List<String> outcomes) {
        try {
            service.submitTurn(CONVERSATION, "{\"input\":{\"message\":\"" + requestId + "\"}}", requestId);
            outcomes.add("ok");
        } catch (ConversationException busy) {
            outcomes.add(busy.kind() == ConversationException.Kind.BUSY ? "busy" : busy.kind().name());
        }
    }

    private static Run run() {
        return new Run(UUID.randomUUID(), REVISION, AGENT_VERSION, RUNTIME, "{}", RunStatus.QUEUED, null, 0, NOW, NOW);
    }

    /** Serializes submissions the way a row lock does; releases on the last write. */
    private static final class SerializedRepository implements ConversationRepository {
        private final Object monitor = new Object();
        private final Conversation conversation = new Conversation(CONVERSATION, DEPLOYMENT, REVISION,
                AGENT_VERSION, RUNTIME, ConversationStatus.ACTIVE, NOW, NOW);
        private final List<ConversationTurn> turns = java.util.Collections.synchronizedList(new ArrayList<>());
        private boolean inSubmit;
        private int activeTurns;
        private Runnable onFirstLock = () -> { };

        @Override
        public Optional<Conversation> lockById(UUID id) {
            synchronized (monitor) {
                while (inSubmit) {
                    try {
                        monitor.wait(1000);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return Optional.empty();
                    }
                }
                inSubmit = true;
            }
            onFirstLock.run();
            onFirstLock = () -> { };
            return Optional.of(conversation);
        }

        @Override
        public Optional<TurnLookup> findTurnByRequest(UUID conversationId, String requestId) {
            return Optional.empty();
        }

        @Override
        public boolean hasActiveTurn(UUID conversationId) {
            boolean active = activeTurns > 0;
            if (active) release();
            return active;
        }

        @Override
        public long nextTurnSeq(UUID conversationId) {
            return turns.size() + 1L;
        }

        @Override
        public ConversationTurn insertTurn(UUID id, UUID conversationId, long seq, UUID runId, String requestId,
                                           String requestHash, Instant now) {
            ConversationTurn turn = new ConversationTurn(id, conversationId, seq, runId, requestId,
                    ConversationTurnState.QUEUED, now);
            turns.add(turn);
            activeTurns += 1;
            return turn;
        }

        @Override
        public void touch(UUID id, ConversationStatus status, Instant now) {
            release();
        }

        private void release() {
            synchronized (monitor) {
                inSubmit = false;
                monitor.notifyAll();
            }
        }

        @Override
        public CreateResult createIfAbsent(NewConversation request) {
            return new CreateResult(conversation, request.requestHash(), true);
        }

        @Override
        public Optional<Conversation> findById(UUID id) {
            return Optional.of(conversation);
        }

        @Override
        public List<ConversationTurn> listTurns(UUID conversationId) {
            return List.copyOf(turns);
        }

        @Override
        public List<ConversationEvent> listEvents(UUID conversationId, long afterSeq, long afterCursor, int limit) {
            return List.of();
        }

        @Override
        public void bindRunConversation(UUID runId, UUID conversationId, long seq) {
            // Binding is irrelevant to admission ordering, so this fake records nothing.
        }

        @Override
        public Optional<UUID> findConversationIdByRunId(UUID runId) {
            return Optional.empty();
        }
    }
}
