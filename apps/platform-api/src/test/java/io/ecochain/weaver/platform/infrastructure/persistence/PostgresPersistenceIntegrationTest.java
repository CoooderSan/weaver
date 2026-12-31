package io.ecochain.weaver.platform.infrastructure.persistence;

import io.ecochain.weaver.platform.application.RunApplicationService;
import io.ecochain.weaver.platform.application.CreateAgentVersionService;
import io.ecochain.weaver.platform.application.AgentVersionAlreadyExistsException;
import io.ecochain.weaver.platform.application.AgentVersionDigestAlreadyExistsException;
import io.ecochain.weaver.platform.application.runtime.RuntimeAdmissionGate;
import io.ecochain.weaver.platform.application.runtime.RuntimeBindingAuthority;
import io.ecochain.weaver.platform.application.runtime.RuntimeDispatchSnapshotPort;
import io.ecochain.weaver.platform.domain.model.Run;
import io.ecochain.weaver.platform.domain.model.RunEvent;
import io.ecochain.weaver.platform.domain.model.RunStatus;
import io.ecochain.weaver.platform.domain.repository.RunRepository;
import io.ecochain.weaver.platform.domain.repository.RunEventRepository;
import io.ecochain.weaver.platform.domain.repository.OutboxRepository;
import io.ecochain.weaver.platform.domain.repository.PlatformRepository;
import io.ecochain.weaver.platform.infrastructure.persistence.repository.EventCursorConflictException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@Testcontainers(disabledWithoutDocker = true)
class PostgresPersistenceIntegrationTest {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired private JdbcTemplate jdbc;
    @Autowired private RunRepository runs;
    @Autowired private RunEventRepository events;
    @Autowired private RunApplicationService runApplicationService;
    @Autowired private CreateAgentVersionService createAgentVersionService;
    @Autowired private OutboxRepository outbox;
    @Autowired private PlatformRepository platform;
    @Autowired private RuntimeAdmissionGate gate;
    @Autowired private RuntimeDispatchSnapshotPort dispatchSnapshots;
    @Autowired private PlatformTransactionManager transactionManager;

    private UUID agentId;
    private UUID versionId;
    private UUID runtimeId;
    private UUID deploymentId;
    private UUID revisionId;

    @BeforeEach
    void seedReferences() {
        jdbc.execute("TRUNCATE audit_record, outbox_event, run_event, run_result, run_caller_evidence, platform_run, "
                + "invoker_deployment_binding, invoker_credential, invoker, "
                + "deployment_revision, deployment, runtime_registration, agent_version, agent_definition CASCADE");

        OffsetDateTime now = Instant.parse("2026-09-04T00:00:00Z").atOffset(ZoneOffset.UTC);
        agentId = UUID.randomUUID();
        versionId = UUID.randomUUID();
        runtimeId = UUID.randomUUID();
        deploymentId = UUID.randomUUID();
        revisionId = UUID.randomUUID();
        jdbc.update("INSERT INTO agent_definition VALUES (?, ?, '', ?, ?, ?)",
                agentId, "test-agent", "test", now, now);
        jdbc.update("INSERT INTO agent_version VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb), ?)",
                versionId, agentId, "1.0.0", "oci://registry/test:1.0.0",
                "sha256:" + "a".repeat(64), "{}", now);
        jdbc.update("INSERT INTO runtime_registration VALUES (?, ?, ?, ?, CAST(? AS jsonb), CAST(? AS jsonb), ?, NULL, ?, ?)",
                runtimeId, "runtime-1", "1.0.0", "http://runtime.local", "[]",
                "{\"enabled\":false,\"sessionDeepLink\":\"none\"}", "healthy", now, now);
        jdbc.update("INSERT INTO deployment(id, name, created_at, updated_at) VALUES (?, ?, ?, ?)",
                deploymentId, "deployment-1", now, now);
        jdbc.update("INSERT INTO deployment_revision VALUES (?, ?, 1, ?, ?, CAST(? AS jsonb), ?)",
                revisionId, deploymentId, versionId, runtimeId, "{}", now);
        jdbc.update("UPDATE deployment SET active_revision_id = ? WHERE id = ?", revisionId, deploymentId);
    }

    @Test
    void dispatchSnapshotMapsOnlyBindingPresenceToNeutralAuthority() {
        Instant now = Instant.parse("2026-09-04T00:00:00Z");
        Run run = new Run(UUID.randomUUID(), revisionId, versionId, runtimeId, "{\"prompt\":\"test\"}", now);
        runs.createIdempotently(run, "principal:test", "snapshot-authority");
        Run claimed = runs.claimDispatchable(run.id(), "worker", Duration.ofSeconds(30), now).orElseThrow();

        var gateway = dispatchSnapshots.load(run.id()).orElseThrow();
        assertThat(gateway.status()).isEqualTo(RunStatus.DISPATCHING);
        assertThat(gateway.request().runId()).isEqualTo(run.id());
        assertThat(gateway.request().deploymentRevisionId()).isEqualTo(revisionId);
        assertThat(gateway.request().agentVersionId()).isEqualTo(versionId);
        assertThat(gateway.request().runtimeId()).isEqualTo(runtimeId);
        assertThat(gateway.request().inputJson()).contains("prompt").contains("test");
        assertThat(gateway.request().artifactDigest()).isEqualTo("sha256:" + "a".repeat(64));
        assertThat(gateway.request().runStateVersion()).isEqualTo(claimed.stateVersion());
        assertThat(gateway.request().fencingToken()).isOne();
        assertThat(gateway.request().existingExecutionId()).isNull();
        assertThat(gateway.request().bindingAuthority()).isEqualTo(RuntimeBindingAuthority.GATEWAY);
    }

    @Test
    void piRuntimeCapabilityAloneDoesNotProvideDurableExecutionAuthority() {
        Instant now = Instant.parse("2026-09-04T00:00:00Z");
        jdbc.update("UPDATE runtime_registration SET capabilities=CAST(? AS jsonb) WHERE id=?",
                "[\"pi-runtime\"]", runtimeId);
        Run run = new Run(UUID.randomUUID(), revisionId, versionId, runtimeId, "{\"prompt\":\"pi\"}", now);
        runs.createIdempotently(run, "principal:test", "pi-authority");
        Run claimed = runs.claimDispatchable(run.id(), "worker", Duration.ofSeconds(30), now).orElseThrow();

        var snapshot = dispatchSnapshots.load(run.id()).orElseThrow();
        assertThat(snapshot.status()).isEqualTo(RunStatus.DISPATCHING);
        assertThat(snapshot.request().bindingAuthority()).isEqualTo(RuntimeBindingAuthority.GATEWAY);
        assertThat(snapshot.request().fencingToken()).isOne();
        assertThat(snapshot.request().runStateVersion()).isEqualTo(claimed.stateVersion());
    }

    @Test
    void explicitPiDevelopmentBindingProvidesDurableExecutionAuthorityWithoutLegacyBinding() {
        Instant now = Instant.parse("2026-09-04T00:00:00Z");
        jdbc.update("UPDATE runtime_registration SET capabilities=CAST(? AS jsonb) WHERE id=?",
                "[\"pi-runtime\"]", runtimeId);
        UUID piDeploymentId = UUID.randomUUID();
        UUID piRevisionId = UUID.randomUUID();
        OffsetDateTime atNow = now.atOffset(ZoneOffset.UTC);
        jdbc.update("INSERT INTO deployment(id, name, created_at, updated_at) VALUES (?, ?, ?, ?)",
                piDeploymentId, "deployment-pi", atNow, atNow);
        jdbc.update("""
                INSERT INTO deployment_revision(id,deployment_id,revision,agent_version_id,runtime_id,configuration,created_at)
                VALUES (?, ?, 1, ?, ?, CAST(? AS jsonb), ?)
                """, piRevisionId, piDeploymentId, versionId, runtimeId, "{}", atNow);
        String provider = "pi-development";
        String canonical = "{\"agentVersionId\":\"" + versionId
                + "\",\"deploymentId\":\"" + piDeploymentId
                + "\",\"deploymentRevisionId\":\"" + piRevisionId
                + "\",\"provider\":\"" + provider
                + "\",\"runtimeId\":\"" + runtimeId + "\"}";
        String digest;
        try {
            digest = "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception error) {
            throw new AssertionError(error);
        }
        jdbc.update("""
                INSERT INTO runtime_execution_binding(deployment_revision_id,deployment_id,agent_version_id,runtime_id,provider,binding_digest)
                VALUES (?, ?, ?, ?, ?, ?)
                """, piRevisionId, piDeploymentId, versionId, runtimeId, provider, digest);
        assertThat(jdbc.queryForObject("SELECT provider FROM runtime_execution_binding WHERE deployment_revision_id=?",
                String.class, piRevisionId)).isEqualTo(provider);

        Run run = new Run(UUID.randomUUID(), piRevisionId, versionId, runtimeId, "{\"prompt\":\"pi\"}", now);
        runs.createIdempotently(run, "principal:test", "pi-binding");
        Run claimed = runs.claimDispatchable(run.id(), "worker", Duration.ofSeconds(30), now).orElseThrow();
        var snapshot = dispatchSnapshots.load(run.id()).orElseThrow();
        assertThat(snapshot.request().bindingAuthority()).isEqualTo(RuntimeBindingAuthority.DURABLE_EXECUTION_PORT);
        assertThat(snapshot.request().fencingToken()).isOne();
        assertThat(snapshot.request().runStateVersion()).isEqualTo(claimed.stateVersion());
    }

    @Test
    void firstDispatchRejectionIsFencedAndCreatesNoRuntimeEvidence() {
        Instant now = Instant.parse("2026-09-04T00:00:00Z");
        Run run = new Run(UUID.randomUUID(), revisionId, versionId, runtimeId, "{}", now);
        runs.createIdempotently(run, "principal:test", "rejected-key");
        Run claimed = runs.claimDispatchable(run.id(), "worker", Duration.ofSeconds(30), now).orElseThrow();
        var capability = gate.acquire(runtimeId, run.id(), 1).orElseThrow().capability();
        assertThat(gate.rejectBeforeAcceptance(capability, "other", claimed.stateVersion(), now)).isFalse();
        assertThat(gate.rejectBeforeAcceptance(new RuntimeAdmissionGate.Capability(runtimeId, run.id(), 2, 0),
                "worker", claimed.stateVersion(), now)).isFalse();
        assertThat(gate.rejectBeforeAcceptance(capability, "worker", claimed.stateVersion() + 1, now)).isFalse();
        assertThat(gate.rejectBeforeAcceptance(capability, "worker", claimed.stateVersion(), now.plusSeconds(30))).isFalse();
        assertThat(gate.rejectBeforeAcceptance(capability, "worker", claimed.stateVersion(), now.plusSeconds(1))).isTrue();
        Run failed = runs.findById(run.id()).orElseThrow();
        assertThat(failed.status()).isEqualTo(RunStatus.FAILED);
        assertThat(failed.sessionId()).isNull();
        assertThat(failed.stateVersion()).isEqualTo(claimed.stateVersion() + 1);
        assertThat(platform.findRunResult(run.id())).isEmpty();
        assertThat(platform.listEvents(run.id(), -1)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM run_result WHERE run_id=?", Long.class, run.id())).isZero();
        assertThat(jdbc.queryForObject("SELECT lease_owner FROM platform_run WHERE id=?", String.class, run.id())).isNull();
        assertThat(platform.bindAccepted(run.id(), "worker", 1, "late-session", now.plusSeconds(2))).isFalse();
        assertThat(runs.claimDispatchable(run.id(), "other", Duration.ofSeconds(30), now.plusSeconds(31))).isEmpty();
    }

    @Test
    void explicit503Then422ClosesRunAndReleasesCurrentGenerationAtomically() {
        Instant now = Instant.parse("2026-09-04T00:00:00Z");
        Run run = new Run(UUID.randomUUID(), revisionId, versionId, runtimeId, "{}", now);
        runs.createIdempotently(run, "principal:test", "preaccept-retry");
        runs.claimDispatchable(run.id(), "worker", Duration.ofSeconds(30), now).orElseThrow();
        var first = gate.acquire(runtimeId, run.id(), 1).orElseThrow().capability();
        assertThat(gate.acquire(runtimeId, run.id(), 2)).isEmpty();
        gate.settle(first, RuntimeAdmissionGate.Settlement.RETRY_BEFORE_SIDE_EFFECT);
        var retryAt = now.plusSeconds(31);
        Run second = runs.claimDispatchable(run.id(), "worker", Duration.ofSeconds(30), retryAt).orElseThrow();
        var cap = gate.acquire(runtimeId, run.id(), 2).orElseThrow().capability();
        var stale = new RuntimeAdmissionGate.Capability(runtimeId, run.id(), 2, 0, cap.dispatchGeneration() + 1);
        assertThat(gate.rejectBeforeAcceptance(stale, "worker", second.stateVersion(), retryAt)).isFalse();
        assertThat(gate.rejectBeforeAcceptance(cap, "worker", second.stateVersion(), retryAt)).isTrue();
        assertThat(runs.findById(run.id()).orElseThrow().status()).isEqualTo(RunStatus.FAILED);
        assertThat(jdbc.queryForList("SELECT state FROM runtime_dispatch_capability WHERE run_id=?", String.class,
                run.id())).containsExactly("RELEASED", "RELEASED");
        assertThat(platform.findRunResult(run.id())).isEmpty();
        assertThat(platform.listEvents(run.id(), -1)).isEmpty();
    }

    @Test
    void expiredUnsentClaimCannotSubmitAndDoesNotBlockRejection() {
        Instant now = Instant.parse("2026-09-04T00:00:00Z");
        Run run = new Run(UUID.randomUUID(), revisionId, versionId, runtimeId, "{}", now);
        runs.createIdempotently(run, "principal:test", "crash-before-acquire");
        runs.claimDispatchable(run.id(), "old", Duration.ofSeconds(30), now).orElseThrow();
        Instant later = now.plusSeconds(31);
        assertThat(gate.acquireClaimed(runtimeId, run.id(), 1, "old", later)).isEmpty();
        Run second = runs.claimDispatchable(run.id(), "new", Duration.ofSeconds(30), later).orElseThrow();
        assertThat(gate.acquireClaimed(runtimeId, run.id(), 1, "old", later)).isEmpty();
        assertThat(gate.acquireClaimed(runtimeId, run.id(), 2, "old", later)).isEmpty();
        var cap = gate.acquireClaimed(runtimeId, run.id(), 2, "new", later).orElseThrow().capability();
        assertThat(gate.rejectBeforeAcceptance(cap, "new", second.stateVersion(), later)).isTrue();
    }

    @Test
    void missingOrAcceptedPriorFenceCannotAuthorizeAnotherRejection() {
        Instant now = Instant.parse("2026-09-04T00:00:00Z");
        for (boolean missing : List.of(true, false)) {
            Run run = new Run(UUID.randomUUID(), revisionId, versionId, runtimeId, "{}", now);
            runs.createIdempotently(run, "principal:test", "uncertain-" + missing);
            runs.claimDispatchable(run.id(), "worker", Duration.ofSeconds(30), now).orElseThrow();
            if (missing) jdbc.update("DELETE FROM runtime_unsent_claim WHERE run_id=?", run.id());
            if (!missing) {
                var first = gate.acquire(runtimeId, run.id(), 1).orElseThrow().capability();
                gate.settle(first, RuntimeAdmissionGate.Settlement.ACCEPTED);
            }
            Instant retryAt = now.plusSeconds(31);
            Run second = runs.claimDispatchable(run.id(), "worker", Duration.ofSeconds(30), retryAt).orElseThrow();
            var cap = gate.acquire(runtimeId, run.id(), 2).orElseThrow().capability();
            assertThat(gate.rejectBeforeAcceptance(cap, "worker", second.stateVersion(), retryAt)).isFalse();
            assertThat(runs.findById(run.id()).orElseThrow().status()).isEqualTo(RunStatus.DISPATCHING);
            assertThat(gate.acquire(runtimeId, run.id(), 3)).isEmpty();
        }
    }

    @Test
    void reclaimedAmbiguousDispatchCannotBeDeclaredRejectedEvenWithoutLocalSession() {
        Instant now = Instant.parse("2026-09-04T00:00:00Z");
        Run run = new Run(UUID.randomUUID(), revisionId, versionId, runtimeId, "{}", now);
        runs.createIdempotently(run, "principal:test", "ambiguous-key");
        Run first = runs.claimDispatchable(run.id(), "worker", Duration.ofSeconds(30), now).orElseThrow();
        var capability = gate.acquire(runtimeId, run.id(), 1).orElseThrow().capability();
        Run second = runs.claimDispatchable(run.id(), "worker", Duration.ofSeconds(30), now.plusSeconds(31)).orElseThrow();
        assertThat(gate.rejectBeforeAcceptance(capability, "worker", first.stateVersion(), now.plusSeconds(32))).isFalse();
        assertThat(gate.rejectBeforeAcceptance(new RuntimeAdmissionGate.Capability(runtimeId, run.id(), 2, 0),
                "worker", second.stateVersion(), now.plusSeconds(32))).isFalse();
        assertThat(runs.findById(run.id()).orElseThrow().status()).isEqualTo(RunStatus.DISPATCHING);
        assertThat(platform.bindAccepted(run.id(), "worker", 2, "reconciled-session", now.plusSeconds(32))).isTrue();
        assertThat(runs.findById(run.id()).orElseThrow().sessionId()).isEqualTo("reconciled-session");
    }

    @Test
    void acceptedCallbackRacePreventsRejectionAndPreservesTheRealTerminalResult() throws Exception {
        Instant now = Instant.parse("2026-09-04T00:00:00Z");
        Run run = new Run(UUID.randomUUID(), revisionId, versionId, runtimeId, "{}", now);
        runs.createIdempotently(run, "principal:test", "callback-rejection-race");
        Run claimed = runs.claimDispatchable(run.id(), "worker", Duration.ofSeconds(30), now).orElseThrow();
        var capability = gate.acquire(runtimeId, run.id(), 1).orElseThrow().capability();
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        CountDownLatch callbackLocked = new CountDownLatch(1), releaseCallback = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            var callback = CompletableFuture.supplyAsync(() -> transaction.execute(ignored -> {
                platform.lockCallbackRun(run.id());
                assertThat(platform.bindAccepted(run.id(), "worker", 1, "real-session", now.plusSeconds(1))).isTrue();
                callbackLocked.countDown(); await(releaseCallback);
                return platform.completeRun(run.id(), "real-session", "succeeded",
                        "{\"runId\":\"" + run.id() + "\",\"sessionId\":\"real-session\",\"outcome\":\"succeeded\",\"artifacts\":[]}",
                        now.plusSeconds(1), now.plusSeconds(1));
            }), executor);
            assertThat(callbackLocked.await(5, TimeUnit.SECONDS)).isTrue();
            var rejection = CompletableFuture.supplyAsync(() -> gate.rejectBeforeAcceptance(capability, "worker",
                    claimed.stateVersion(), now.plusSeconds(2)), executor);
            releaseCallback.countDown();
            assertThat(callback.get(5, TimeUnit.SECONDS)).isEqualTo(PlatformRepository.CompletionOutcome.COMPLETED);
            assertThat(rejection.get(5, TimeUnit.SECONDS)).isFalse();
            assertThat(runs.findById(run.id()).orElseThrow().status()).isEqualTo(RunStatus.SUCCEEDED);
            assertThat(runs.findById(run.id()).orElseThrow().sessionId()).isEqualTo("real-session");
            assertThat(platform.findRunResult(run.id())).isPresent();
        } finally { releaseCallback.countDown(); executor.shutdownNow(); }
    }

    @Test
    void callbackCanBindHostIdentityBeforeDispatcherBindsTheAcceptedResponse() {
        Instant now = Instant.parse("2026-09-04T00:00:00Z");
        Run run = new Run(UUID.randomUUID(), revisionId, versionId, runtimeId, "{}", now);
        runs.createIdempotently(run, "principal:test", "callback-before-dispatcher-bind");
        Run claimed = runs.claimDispatchable(run.id(), "worker", Duration.ofSeconds(30), now).orElseThrow();

        assertThat(platform.bindCallbackAccepted(run.id(), UUID.randomUUID(), "real-session", now.plusSeconds(1)))
                .isFalse();
        assertThat(platform.bindCallbackAccepted(run.id(), runtimeId, "real-session", now.plusSeconds(1)))
                .isTrue();
        assertThat(runs.findById(run.id()).orElseThrow().status()).isEqualTo(RunStatus.RUNNING);
        assertThat(platform.bindCallbackAccepted(run.id(), runtimeId, "other-session", now.plusSeconds(2)))
                .isFalse();
        assertThat(platform.appendEvent(new RunEvent(run.id(), "real-session", 0, "run.started",
                now.plusSeconds(1), "{}"))).isEqualTo(PlatformRepository.EventAppendOutcome.INSERTED);
        assertThat(platform.completeRun(run.id(), "real-session", "succeeded",
                "{\"runId\":\"" + run.id() + "\",\"sessionId\":\"real-session\","
                        + "\"outcome\":\"succeeded\",\"artifacts\":[]}", now.plusSeconds(2), now.plusSeconds(2)))
                .isEqualTo(PlatformRepository.CompletionOutcome.COMPLETED);
        Run completed = runs.findById(run.id()).orElseThrow();
        assertThat(completed.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(completed.sessionId()).isEqualTo("real-session");
        assertThat(platform.bindAccepted(run.id(), "worker", claimed.stateVersion(), "real-session", now.plusSeconds(3)))
                .isFalse();
    }

    @Test
    void idempotencyKeyReturnsTheExistingRunAndRejectsDifferentPayload() {
        Instant now = Instant.parse("2026-09-04T00:00:00Z");
        Run first = new Run(UUID.randomUUID(), revisionId, versionId, runtimeId, "{\"value\":1}", now);

        RunRepository.CreationResult created = runs.createIdempotently(first, "principal:test", "key-1");
        RunRepository.CreationResult replayed = runs.createIdempotently(first, "principal:test", "key-1");

        assertThat(created.created()).isTrue();
        assertThat(replayed.created()).isFalse();
        assertThat(replayed.run().id()).isEqualTo(first.id());

        Run conflicting = new Run(UUID.randomUUID(), revisionId, versionId, runtimeId, "{\"value\":2}", now);
        assertThatThrownBy(() -> runs.createIdempotently(conflicting, "principal:test", "key-1"))
                .hasMessageContaining("different request");
    }

    @Test
    void terminalStateCannotBeOverwrittenAndCursorIsDeduplicated() {
        Instant now = Instant.parse("2026-09-04T00:00:00Z");
        Run run = new Run(UUID.randomUUID(), revisionId, versionId, runtimeId, "{}", now);
        runs.createIdempotently(run, "principal:test", "terminal-key");

        assertThat(runs.transition(run.id(), RunStatus.QUEUED, RunStatus.CANCELLED, 0, now.plusSeconds(1))).isTrue();
        assertThat(runs.transition(run.id(), RunStatus.CANCELLED, RunStatus.RUNNING, 1, now.plusSeconds(2))).isFalse();
        jdbc.update("UPDATE platform_run SET session_id='session-1' WHERE id=?", run.id());
        assertThat(events.appendIfNew(run.id(), "session-1", 1, "message", "{}", now)).isTrue();
        assertThat(events.appendIfNew(run.id(), "session-1", 1, "message", "{}", now)).isFalse();
        assertThatThrownBy(() -> events.appendIfNew(run.id(), "session-1", 1, "different", "{}", now))
                .isInstanceOf(EventCursorConflictException.class)
                .hasMessageContaining("different content");
        assertThatThrownBy(() -> events.appendIfNew(run.id(), "session-1", 1, "message", "{\"changed\":true}", now))
                .isInstanceOf(EventCursorConflictException.class);
    }

    @Test
    void concurrentClaimSkipsLockedRunAndExpiredLeaseCanBeReclaimed() throws Exception {
        Instant now = Instant.parse("2026-09-04T00:00:00Z");
        Run run = new Run(UUID.randomUUID(), revisionId, versionId, runtimeId, "{}", now);
        runs.createIdempotently(run, "principal:test", "claim-key");

        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        CountDownLatch firstClaimed = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            CompletableFuture<List<Run>> first = CompletableFuture.supplyAsync(() ->
                    transaction.execute(ignored -> {
                        List<Run> claimed = runs.claimDispatchable(
                                "worker-1", 1, Duration.ofSeconds(30), now);
                        firstClaimed.countDown();
                        await(releaseFirst);
                        return claimed;
                    }), executor);

            assertThat(firstClaimed.await(5, TimeUnit.SECONDS)).isTrue();
            CompletableFuture<List<Run>> competing = CompletableFuture.supplyAsync(() ->
                    transaction.execute(ignored -> runs.claimDispatchable(
                            "worker-2", 1, Duration.ofSeconds(30), now)), executor);

            assertThat(competing.get(2, TimeUnit.SECONDS)).isEmpty();
            releaseFirst.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS)).extracting(Run::id).containsExactly(run.id());
        } finally {
            releaseFirst.countDown();
            executor.shutdownNow();
        }

        Long firstToken = jdbc.queryForObject(
                "SELECT fencing_token FROM platform_run WHERE id = ?", Long.class, run.id());
        assertThat(firstToken).isEqualTo(1L);
        assertThat(runs.renewLease(run.id(), "worker-2", firstToken,
                Duration.ofSeconds(30), now.plusSeconds(1))).isFalse();

        List<Run> reclaimed = runs.claimDispatchable(
                "worker-2", 1, Duration.ofSeconds(30), now.plusSeconds(31));
        assertThat(reclaimed).extracting(Run::id).containsExactly(run.id());
        assertThat(jdbc.queryForObject(
                "SELECT fencing_token FROM platform_run WHERE id = ?", Long.class, run.id()))
                .isEqualTo(2L);
        assertThat(jdbc.queryForObject(
                "SELECT lease_owner FROM platform_run WHERE id = ?", String.class, run.id()))
                .isEqualTo("worker-2");
        assertThat(runs.renewLease(run.id(), "worker-1", firstToken,
                Duration.ofSeconds(30), now.plusSeconds(32))).isFalse();
    }

    @Test
    void runIdentityMustMatchItsDeploymentRevision() {
        OffsetDateTime now = Instant.parse("2026-09-04T00:00:00Z").atOffset(ZoneOffset.UTC);
        UUID otherRuntimeId = UUID.randomUUID();
        jdbc.update("INSERT INTO runtime_registration VALUES (?, ?, ?, ?, CAST(? AS jsonb), CAST(? AS jsonb), ?, NULL, ?, ?)",
                otherRuntimeId, "runtime-2", "1.0.0", "http://runtime-2.local", "[]",
                "{\"enabled\":false,\"sessionDeepLink\":\"none\"}", "healthy", now, now);

        Run mismatched = new Run(UUID.randomUUID(), revisionId, versionId,
                otherRuntimeId, "{}", now.toInstant());
        assertThatThrownBy(() -> runs.createIdempotently(
                mismatched, "principal:test", "mismatched-binding"))
                .hasMessageContaining("fk_run_revision_binding");
    }

    @Test
    void activeRevisionMustBelongToDeployment() {
        OffsetDateTime now = Instant.parse("2026-09-04T00:00:00Z").atOffset(ZoneOffset.UTC);
        UUID otherDeploymentId = UUID.randomUUID();
        jdbc.update("INSERT INTO deployment(id, name, created_at, updated_at) VALUES (?, ?, ?, ?)",
                otherDeploymentId, "deployment-2", now, now);

        assertThatThrownBy(() -> jdbc.update(
                "UPDATE deployment SET active_revision_id = ? WHERE id = ?", revisionId, otherDeploymentId))
                .hasMessageContaining("fk_deployment_active_revision");
    }

    @Test
    void jsonContractFieldsMustBeObjects() {
        OffsetDateTime now = Instant.parse("2026-09-04T00:00:00Z").atOffset(ZoneOffset.UTC);
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO agent_version VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb), ?)",
                UUID.randomUUID(), agentId, "invalid-manifest", "oci://registry/invalid:1",
                "sha256:" + "b".repeat(64), "[]", now))
                .hasMessageContaining("agent_version_manifest_check");

        Run run = new Run(UUID.randomUUID(), revisionId, versionId, runtimeId, "{}", now.toInstant());
        runs.createIdempotently(run, "principal:test", "event-object-key");
        assertThatThrownBy(() -> events.appendIfNew(run.id(), "session-1", 1, "message", "[]", now.toInstant()))
                .hasMessageContaining("run_event_payload_check");
    }

    @Test
    void agentVersionAuditFailureRollsBackCreation() {
        assertThatThrownBy(() -> createAgentVersionService.create(
                agentId, "2.0.0", URI.create("oci://registry/test:2.0.0"),
                "sha256:" + "c".repeat(64), "{}", null))
                .isInstanceOf(RuntimeException.class);

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM agent_version WHERE agent_id = ? AND version = '2.0.0'",
                Long.class, agentId)).isZero();
    }

    @Test
    void agentVersionUniquenessIsDatabaseBackedAndConflictsAreMapped() {
        String digest = "sha256:" + "d".repeat(64);
        var created = createAgentVersionService.create(
                agentId, "2.0.0", URI.create("oci://registry/test:2.0.0"),
                digest, "{}", "developer");

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM audit_record WHERE resource_id = ?",
                Long.class, created.id().toString())).isOne();
        assertThatThrownBy(() -> createAgentVersionService.create(
                agentId, "2.0.0", URI.create("oci://registry/test:replacement"),
                "sha256:" + "e".repeat(64), "{}", "developer"))
                .isInstanceOf(AgentVersionAlreadyExistsException.class);
        assertThatThrownBy(() -> createAgentVersionService.create(
                agentId, "3.0.0", URI.create("oci://registry/test:3.0.0"),
                digest, "{}", "developer"))
                .isInstanceOf(AgentVersionDigestAlreadyExistsException.class);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM audit_record WHERE resource_type = 'agent-version'",
                Long.class)).isOne();
    }

    @Test
    void concurrentAgentVersionCreationHasOneWinner() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            CompletableFuture<Object> first = CompletableFuture.supplyAsync(() ->
                    createVersionAfter(start, "sha256:" + "e".repeat(64)), executor);
            CompletableFuture<Object> second = CompletableFuture.supplyAsync(() ->
                    createVersionAfter(start, "sha256:" + "f".repeat(64)), executor);
            start.countDown();

            List<Object> outcomes = List.of(
                    first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS));
            assertThat(outcomes).filteredOn(UUID.class::isInstance).hasSize(1);
            assertThat(outcomes).filteredOn(AgentVersionAlreadyExistsException.class::isInstance)
                    .hasSize(1);
            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM agent_version WHERE agent_id = ? AND version = 'concurrent'",
                    Long.class, agentId)).isOne();
            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM audit_record WHERE resource_type = 'agent-version'",
                    Long.class)).isOne();
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    private Object createVersionAfter(CountDownLatch start, String digest) {
        await(start);
        try {
            return createAgentVersionService.create(
                    agentId, "concurrent", URI.create("oci://registry/test:" + digest.substring(7, 15)),
                    digest, "{}", "developer").id();
        } catch (RuntimeException failure) {
            return failure;
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("timed out waiting to release transaction");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting to release transaction", interrupted);
        }
    }

    @Test
    void databaseRejectsAgentVersionMutation() {
        assertThatThrownBy(() -> jdbc.update("UPDATE agent_version SET version = '2.0.0' WHERE id = ?", versionId))
                .hasMessageContaining("immutable");
    }

    @Test
    void outboxClaimsWithFencingAndPublishesOnlyForTheCurrentLease() {
        Instant now = Instant.parse("2026-09-04T00:00:00Z");
        Run run = new Run(UUID.randomUUID(), revisionId, versionId, runtimeId, "{}", now);
        runs.createIdempotently(run, "principal:test", "outbox-key");
        jdbc.update("""
                INSERT INTO outbox_event(id,aggregate_type,aggregate_id,event_type,payload,available_at,created_at)
                VALUES (?,'run',?,'run.dispatch',jsonb_build_object('runId',CAST(? AS text)),?,?)
                """, UUID.randomUUID(), run.id(), run.id(), now.atOffset(ZoneOffset.UTC), now.atOffset(ZoneOffset.UTC));

        OutboxRepository.WorkItem first = outbox.claim("worker-1", 1, Duration.ofSeconds(30), now).getFirst();
        assertThat(first.aggregateId()).isEqualTo(run.id());
        assertThat(first.attemptCount()).isOne();
        assertThat(first.fencingToken()).isOne();
        assertThat(outbox.publish(first.eventId(), "worker-2", first.fencingToken(), now)).isFalse();
        assertThat(outbox.claim("worker-2", 1, Duration.ofSeconds(30), now.plusSeconds(1))).isEmpty();

        OutboxRepository.WorkItem reclaimed = outbox.claim(
                "worker-2", 1, Duration.ofSeconds(30), now.plusSeconds(31)).getFirst();
        assertThat(reclaimed.fencingToken()).isEqualTo(2);
        assertThat(reclaimed.attemptCount()).isEqualTo(2);
        assertThat(outbox.publish(first.eventId(), "worker-1", first.fencingToken(), now.plusSeconds(32))).isFalse();
        assertThat(outbox.publish(reclaimed.eventId(), "worker-2", reclaimed.fencingToken(), now.plusSeconds(32))).isTrue();
        assertThat(outbox.claim("worker-3", 1, Duration.ofSeconds(30), now.plusSeconds(60))).isEmpty();
    }

    @Test
    void auditFailureRollsBackRunCreation() {
        UUID runId = UUID.randomUUID();

        assertThatThrownBy(() -> runApplicationService.create(runId, revisionId, versionId,
                runtimeId, "{}", null, "principal:test", "audit-failure-key"))
                .isInstanceOf(RuntimeException.class);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM platform_run WHERE id = ?", Long.class, runId))
                .isZero();
    }
}
