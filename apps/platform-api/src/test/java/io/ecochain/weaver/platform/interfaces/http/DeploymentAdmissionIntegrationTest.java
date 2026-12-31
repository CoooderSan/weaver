package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.ecochain.weaver.platform.application.admission.*;
import io.ecochain.weaver.platform.application.publication.*;
import io.ecochain.weaver.platform.infrastructure.persistence.mapper.DeploymentAdmissionMapper;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.*;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import java.net.URI;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** Actual PostgreSQL/transactions/security. Gateway mock is data-only, not a Host execution proof. */
@SpringBootTest @AutoConfigureMockMvc @ActiveProfiles("local") @Testcontainers
class DeploymentAdmissionIntegrationTest {
    @Container static final PostgreSQLContainer<?> POSTGRES=new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url",POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username",POSTGRES::getUsername);
        registry.add("spring.datasource.password",POSTGRES::getPassword);
        registry.add("weaver.platform.local.user-token",()->"deployment-user-fixture");
        registry.add("weaver.platform.local.runtime-token",()->"deployment-runtime-fixture");
        registry.add("weaver.platform.local.platform-token",()->"deployment-platform-fixture");
        registry.add("weaver.platform.dispatcher.enabled",()->false);
        registry.add("weaver.platform.admission.worker-enabled",()->false);
    }
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired DeploymentAdmissions admissions;
    @Autowired DeploymentAdmissionMapper mapper;
    @Autowired DeploymentAdmissionWorker worker;
    @Autowired io.ecochain.weaver.platform.domain.repository.ReleaseReadinessRepository releases;
    @Autowired PlatformTransactionManager transactions;
    @Autowired io.ecochain.weaver.platform.domain.repository.PlatformRepository platform;
    @Autowired io.ecochain.weaver.platform.infrastructure.persistence.mapper.PublicationCommandMapper publications;
    @MockitoBean AgentHostGateway hosts;
    @MockitoBean ManagedRuntimeAuthority authority;
    UUID runtimeId,versionId;
    ObjectNode catalog;
    ManagedRuntimeAuthority.Binding binding;

    @BeforeEach void prepare() throws Exception {
        jdbc.update("UPDATE deployment_admission_job SET available_at=NULL WHERE status IN ('PENDING','UNKNOWN')");
        UUID agent=UUID.fromString(postJson("/api/v1/agents",json.createObjectNode().put("name",UUID.randomUUID().toString()).put("owner","offline"),null,201).path("id").asText());
        runtimeId=UUID.fromString(postJson("/api/v1/runtimes",AgentAdmissionProtocol.readJson("""
            {"name":"%s","adapterVersion":"1","endpoint":"http://127.0.0.1:1","capabilities":[],"studio":{"enabled":false,"sessionDeepLink":"none"}}
            """.formatted(UUID.randomUUID())),null,201).path("id").asText());
        catalog=PublicationFixtures.catalog(runtimeId);
        binding=new ManagedRuntimeAuthority.Binding(URI.create("http://127.0.0.1:1"),UUID.fromString(catalog.path("hostStateLineageId").asText()),Set.of(PublicationFixtures.CODE));
        when(authority.authority(runtimeId)).thenReturn(binding);
        when(hosts.catalog(runtimeId)).thenAnswer(call->{ assertNoTransaction(); return catalog.deepCopy(); });
        versionId=UUID.fromString(postJson("/api/v1/agents/"+agent+"/publications",PublicationFixtures.request(catalog,"v1",null),UUID.randomUUID().toString(),201).path("id").asText());
        when(hosts.get(eq(runtimeId),anyString())).thenAnswer(call->{ assertNoTransaction(); throw new AgentAdmissionException(AgentAdmissionException.Kind.MISSING,false); });
        when(hosts.put(eq(runtimeId),anyString())).thenAnswer(call->{ assertNoTransaction(); return new AgentHostGateway.Installation(true,receipt(call.getArgument(1))); });
    }
    @Autowired io.ecochain.weaver.platform.application.runtime.RuntimeDispatchSnapshotPort snapshots;
    @Autowired io.ecochain.weaver.platform.domain.repository.RunRepository runs;

    @Test void codePublicationBindsExactDigestUntilDispatchAndRequiresAnAttestedReceipt() throws Exception {
        when(authority.authority(runtimeId)).thenAnswer(call -> new ManagedRuntimeAuthority.Binding(
                binding.endpoint(), binding.lineageId(), binding.codeDigests(), WeaverCanonicalJson.serialize(catalog)));
        ObjectNode descriptor = PublicationFixtures.withCodeArtifact(catalog);
        ObjectNode request = PublicationFixtures.request(catalog, "code-v1", "report");
        ((ObjectNode) request.path("source").path("definition")).set("codeArtifact", descriptor);
        UUID agent = id(postJson("/api/v1/agents", json.createObjectNode().put("name", UUID.randomUUID().toString())
                .put("owner", "offline"), null, 201));
        String endpoint = "/api/v1/agents/" + agent + "/publications";
        String key = UUID.randomUUID().toString();
        JsonNode published = postJson(endpoint, request, key, 201);
        versionId = id(published);
        assertThat(postJson(endpoint, request, key, 200)).isEqualTo(published);
        descriptor.put("manifestDigest", "sha256:" + "e".repeat(64));
        postJson(endpoint, request, key, 409);
        postJson(endpoint, request, UUID.randomUUID().toString(), 409);
        descriptor.put("manifestDigest", "sha256:" + "c".repeat(64));

        var report = java.nio.file.Files.readString(java.nio.file.Path.of("ops/code-artifact-retention.sql"));
        assertThat(jdbc.queryForMap(report)).containsEntry("recommendation", "REVIEW_EXTERNAL_PINS");

        // A legacy receipt cannot approve code just by echoing the request digest.
        UUID legacy = id(deploy("legacy-receipt"));
        worker.tick();
        assertThat(admissions.view(legacy).status()).isNotEqualTo("ready");
        assertNoRunSideEffects(legacy, 409);

        doAnswer(call -> {
            ObjectNode response = (ObjectNode) receipt(call.getArgument(1));
            return new AgentHostGateway.Installation(true, response.put("codeArtifactDigest", PublicationFixtures.BUNDLE));
        }).when(hosts).put(eq(runtimeId), anyString());
        UUID ready = id(deploy("code-ready"));
        UUID lostResponse = id(deploy("code-lost-response"));
        // A pending deployment recovers against the frozen bundle, even after another
        // extension is approved. Fresh deployments recheck the original artifact against live approvals.
        ((com.fasterxml.jackson.databind.node.ArrayNode) catalog.path("compositions").get(0)
                .get("approvedCodeArtifactDigests")).add("sha256:" + "f".repeat(64));
        catalog.remove("catalogDigest");
        catalog.put("catalogDigest", WeaverCanonicalJson.digest(catalog));
        worker.tick();
        assertThat(admissions.view(ready).status()).isEqualTo("ready");
        var renewed = deploy("code-renewed");
        assertThat(admissions.view(id(renewed)).status()).isEqualTo("pending");
        ObjectNode body = json.createObjectNode().put("deploymentId", ready.toString());
        body.putObject("input");
        UUID runId = id(postJson("/api/v1/runs", body, UUID.randomUUID().toString(), 201));
        assertThat(runs.claimDispatchable(runId, "artifact-test", java.time.Duration.ofSeconds(20), Instant.now())).isPresent();
        var dispatched = snapshots.load(runId).orElseThrow().request();
        assertThat(dispatched.artifactDigest()).isEqualTo(published.path("digest").asText());
        assertThat(WeaverCanonicalJson.parse(dispatched.agentDocumentCanonical()).get("codeArtifact"))
                .isEqualTo(descriptor);
        assertThat(jdbc.queryForMap(report)).containsEntry("bundle", PublicationFixtures.BUNDLE)
                .containsEntry("recommendation", "RETAIN").containsEntry("in_flight", true)
                .containsEntry("active", true).containsEntry("admission", true).containsEntry("resumable", false);
        jdbc.update("""
                INSERT INTO conversation(id, deployment_id, deployment_revision_id, agent_version_id, runtime_id,
                    created_by, create_key, create_hash, status, created_at, last_active_at)
                VALUES (?, ?, ?, ?, ?, 'fixture', 'one', 'sha256:' || repeat('a',64), 'IDLE', now(), now())
                """, UUID.randomUUID(), ready, dispatched.deploymentRevisionId(), versionId, runtimeId);
        assertThat(jdbc.queryForMap(report)).containsEntry("resumable", true);

        // Even a perfect receipt obtained before revocation cannot restore approval.
        doAnswer(call -> {
            ObjectNode response = (ObjectNode) receipt(call.getArgument(1));
            return response.put("codeArtifactDigest", PublicationFixtures.BUNDLE);
        }).when(hosts).get(eq(runtimeId), anyString());
        ObjectNode composition = (ObjectNode) catalog.path("compositions").get(0);
        composition.putArray("approvedCodeArtifactDigests").add("sha256:" + "f".repeat(64));
        catalog.remove("catalogDigest");
        catalog.put("catalogDigest", WeaverCanonicalJson.digest(catalog));
        worker.tick();
        assertThat(admissions.view(lostResponse).status()).isEqualTo("rejected");
        postJson("/api/v1/deployments",request("revoked"),UUID.randomUUID().toString(),400);
        assertThat(admissions.view(lostResponse).reasonCode()).isEqualTo("host-not-approved");
        assertNoRunSideEffects(ready, 409);

        // Approving the digest for a different target ABI must not admit the old deployment.
        composition.putArray("approvedCodeArtifactDigests").add(PublicationFixtures.BUNDLE);
        ((ObjectNode) composition.path("codeArtifactTarget")).put("nodeModuleAbi", "138");
        catalog.remove("catalogDigest");
        catalog.put("catalogDigest", WeaverCanonicalJson.digest(catalog));
        assertNoRunSideEffects(ready, 409);
        doThrow(new AgentAdmissionException(AgentAdmissionException.Kind.UNAVAILABLE, true))
                .when(authority).authority(runtimeId);
        assertNoRunSideEffects(ready, 503);
    }

    @Test void unrelatedApprovalDoesNotInvalidateDeclarativeVersion() throws Exception {
        UUID agent = id(postJson("/api/v1/agents", json.createObjectNode().put("name",UUID.randomUUID().toString())
                .put("owner","offline"), null, 201));
        versionId = id(postJson("/api/v1/agents/"+agent+"/publications", PublicationFixtures.request(catalog,"v1","ordinary"),
                UUID.randomUUID().toString(),201));
        PublicationFixtures.withCodeArtifact(catalog);
        var deployment = deploy("still-approved");
        worker.tick();
        assertThat(admissions.view(id(deployment)).status()).isEqualTo("ready");
    }

    @Test void declarativeReadmissionRejectsReducedOutputLimit() throws Exception {
        when(authority.authority(runtimeId)).thenAnswer(call -> new ManagedRuntimeAuthority.Binding(
                binding.endpoint(), binding.lineageId(), binding.codeDigests(), WeaverCanonicalJson.serialize(catalog)));
        var deployed = deploy("reduced-limit");
        worker.tick();
        assertThat(admissions.view(id(deployed)).status()).isEqualTo("ready");
        jdbc.update("UPDATE deployment_admission_job SET status='PENDING', receipt_canonical=NULL, available_at=now() WHERE revision_id=?",
                UUID.fromString(deployed.path("activeRevisionId").asText()));
        ((ObjectNode)catalog.path("compositions").get(0).path("policies").get(0)).put("maxOutputTokens", 64);
        catalog.remove("catalogDigest");
        catalog.put("catalogDigest", WeaverCanonicalJson.digest(catalog));
        worker.tick();
        assertThat(admissions.view(id(deployed)).status()).isEqualTo("rejected");
        assertNoRunSideEffects(id(deployed),409);
    }

    @Test void missingSharedReceiptRequeuesOnlyUnconfirmedPiRevisions() throws Exception {
        var missing = deploy("missing-shared");
        worker.tick();
        var confirmed = deploy("confirmed-shared");
        worker.tick();
        var revision = UUID.fromString(confirmed.path("activeRevisionId").asText());
        jdbc.update("INSERT INTO runtime_host_lineage VALUES (?, ?, now())", runtimeId, binding.lineageId());
        jdbc.update("""
                INSERT INTO runtime_host_admission_receipt
                SELECT ?, revision_id, receipt_canonical, now(), now()
                FROM deployment_admission_job WHERE revision_id=?
                """, runtimeId, revision);
        var migration = new org.springframework.core.io.ClassPathResource(
                "db/migration/V45__reconcile_missing_pi_receipts.sql");
        jdbc.execute(migration.getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
        assertThat(admissions.view(id(confirmed)).status()).isEqualTo("ready");
        assertThat(admissions.view(id(missing)).status()).isEqualTo("pending");
        assertNoRunSideEffects(id(missing),409);
        worker.tick();
        assertThat(admissions.view(id(missing)).status()).isEqualTo("ready");
    }

    @Test void pendingReadyAndRunGateKeepExactIdentityAndReplayAfterUnknown() throws Exception {
        JsonNode deployed=deploy("ready"); UUID id=id(deployed),revision=UUID.fromString(deployed.path("activeRevisionId").asText());
        assertThat(admissions.view(id).status()).isEqualTo("pending");
        assertNoRunSideEffects(id,409);
        assertThat(worker.tick()).isEqualTo(DeploymentAdmissionWorker.Outcome.OBSERVED);
        assertThat(admissions.view(id).status()).isEqualTo("ready");
        JsonNode body=json.createObjectNode().put("deploymentId",id.toString()).set("input",json.createObjectNode());
        String key=UUID.randomUUID().toString();
        JsonNode run=postJson("/api/v1/runs",body,key,201);
        assertThat(run.path("deploymentRevisionId").asText()).isEqualTo(revision.toString());
        jdbc.update("UPDATE deployment_admission_job SET status='UNKNOWN',receipt_canonical=NULL WHERE revision_id=?",revision);
        assertThat(postJson("/api/v1/runs",body,key,200).path("id")).isEqualTo(run.path("id"));
        assertNoRunSideEffects(id,409);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_event WHERE event_type NOT IN ('run.dispatch','run.cancel')",Long.class)).isZero();
        for(String field:List.of("bundleCanonical","policy","endpoint","artifactDocumentCanonical")) assertThat(getJson(id).has(field)).isFalse();
    }
    @Test void duplicateDeploymentKeyAndChangedKeyRaceAreAtomic() throws Exception {
        ObjectNode body=request("race"); String key=UUID.randomUUID().toString();
        try(var pool=Executors.newFixedThreadPool(3)) {
            var first=pool.submit(()->rawPost(body,key)); var second=pool.submit(()->rawPost(body,key));
            var results=List.of(first.get(10,TimeUnit.SECONDS),second.get(10,TimeUnit.SECONDS));
            assertThat(results.stream().map(r->r.getResponse().getStatus())).containsExactlyInAnyOrder(201,200);
            assertThat(json.readTree(results.get(0).getResponse().getContentAsString()).path("id"))
                    .isEqualTo(json.readTree(results.get(1).getResponse().getContentAsString()).path("id"));
        }
        postJson("/api/v1/deployments",request("conflicting"),key,409);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM deployment_admission_bundle WHERE agent_version_id=?",Long.class,versionId)).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM deployment_command WHERE idempotency_key=?",Long.class,key)).isOne();
    }
    @Test void committedCreateReplaySurvivesConcurrentCatalogFailure() throws Exception {
        ObjectNode body=request("late-replay"); String key=UUID.randomUUID().toString();
        CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        when(hosts.catalog(runtimeId)).thenAnswer(call->{
            assertNoTransaction();
            if(calls.getAndIncrement()==0) { entered.countDown(); assertThat(release.await(5,TimeUnit.SECONDS)).isTrue(); throw new AgentAdmissionException(AgentAdmissionException.Kind.UNAVAILABLE,false); }
            return catalog;
        });
        try(var pool=Executors.newSingleThreadExecutor()) {
            var late=pool.submit(()->postJson("/api/v1/deployments",body,key,200));
            assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();
            JsonNode first=postJson("/api/v1/deployments",body,key,201); release.countDown();
            JsonNode replay=late.get(5,TimeUnit.SECONDS);
            assertThat(replay.path("id")).isEqualTo(first.path("id"));
            assertThat(replay.path("name")).isEqualTo(first.path("name"));
            assertThat(replay.path("activeRevisionId")).isEqualTo(first.path("activeRevisionId"));
            // 首次响应来自内存态（纳秒精度），重放响应经 PostgreSQL 回读（微秒精度，按四舍五入），
            // 两者最多相差 1 微秒。幂等重放保证的是同一资源，不是逐字节相同的时间戳文本。
            long skewNanos = Math.abs(java.time.Duration.between(
                    Instant.parse(first.path("createdAt").asText()),
                    Instant.parse(replay.path("createdAt").asText())).toNanos());
            assertThat(skewNanos).isLessThanOrEqualTo(1_000L);
        } finally { release.countDown(); }
    }
    @Test void controlledPolicyRuntimeCatalogAndEndpointRejectWithoutOrphans() throws Exception {
        for(String bad:List.of("{\"policyId\":\"fixture\",\"policyVersion\":1,\"timeoutMs\":1001,\"maxOutputTokens\":128}",
                "{\"policyId\":\"unapproved\",\"policyVersion\":1,\"timeoutMs\":1,\"maxOutputTokens\":1}")) {
            var request=request("bad"); request.set("configuration",AgentAdmissionProtocol.readJson(bad));
            postJson("/api/v1/deployments",request,UUID.randomUUID().toString(),422);
        }
        var unknown=request("unknown"); ((ObjectNode)unknown.get("configuration")).put("modelApiKey","synthetic-never-echo");
        assertThat(postJson("/api/v1/deployments",unknown,UUID.randomUUID().toString(),400).toString()).doesNotContain("synthetic-never-echo");
        postJson("/api/v1/deployments",request("missing-key"),null,400);
        when(authority.authority(runtimeId)).thenReturn(new ManagedRuntimeAuthority.Binding(URI.create("http://127.0.0.1:2"),binding.lineageId(),binding.codeDigests()));
        postJson("/api/v1/deployments",request("endpoint"),UUID.randomUUID().toString(),409);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM deployment_admission_bundle WHERE agent_version_id=?",Long.class,versionId)).isZero();
    }
    @Test void mutationAndIncompleteCommandAreRejectedByDatabase() throws Exception {
        JsonNode deployment=deploy("immutable"); UUID id=id(deployment),revision=UUID.fromString(deployment.path("activeRevisionId").asText());
        for(String sql:List.of("UPDATE deployment_admission_bundle SET endpoint=endpoint WHERE revision_id=?",
                "DELETE FROM deployment_admission_bundle WHERE revision_id=?","UPDATE deployment_revision SET configuration='{}'::jsonb WHERE id=?")) {
            assertThatThrownBy(()->jdbc.update(sql,revision)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        }
        assertThatThrownBy(()->jdbc.update("UPDATE runtime_registration SET endpoint='http://127.0.0.1:2' WHERE id=?",runtimeId))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(()->jdbc.update("DELETE FROM deployment_admission_job WHERE revision_id=?",revision))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(()->jdbc.update("DELETE FROM deployment_command WHERE result_id=?",id)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        String missing=UUID.randomUUID().toString();
        assertThatThrownBy(()->new TransactionTemplate(transactions).execute(status->mapper.insertCommand("fixture",missing,PublicationFixtures.CODE,UUID.randomUUID())))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(mapper.command("fixture",missing)).isNull();
        assertThat(jdbc.update("UPDATE runtime_registration SET health='healthy' WHERE id=?",runtimeId)).isOne();
    }
    @Test void leaseExpiryWithoutReclaimAndSuccessorFenceRejectOldWrites() throws Exception {
        JsonNode deployment=deploy("lease"); UUID id=id(deployment);
        var old=admissions.claim(UUID.randomUUID(),1).orElseThrow();
        assertThat(admissions.claim(UUID.randomUUID(),1)).isEmpty();
        jdbc.update("UPDATE deployment_admission_job SET lease_expires_at=clock_timestamp()-INTERVAL '1 second' WHERE revision_id=?",old.revisionId());
        assertThat(admissions.ready(old,receipt(old.canonical()))).isFalse();
        assertThat(admissions.failed(old,"UNKNOWN","host-unavailable",2)).isFalse();
        var next=admissions.claim(UUID.randomUUID(),90).orElseThrow();
        assertThat(next.fence()).isGreaterThan(old.fence());
        assertThat(admissions.ready(old,receipt(old.canonical()))).isFalse();
        assertThat(admissions.ready(next,receipt(next.canonical()))).isTrue();
        assertThat(admissions.view(id).status()).isEqualTo("ready");
    }
    @Test void lostPutResponseReconcilesExactReceiptWithoutSecondPut() throws Exception {
        UUID id=id(deploy("response-loss")); AtomicReference<String> installed=new AtomicReference<>();
        when(hosts.put(eq(runtimeId),anyString())).thenAnswer(call->{ assertNoTransaction(); installed.set(call.getArgument(1)); throw new AgentAdmissionException(AgentAdmissionException.Kind.UNAVAILABLE,true); });
        when(hosts.get(eq(runtimeId),anyString())).thenAnswer(call->{ assertNoTransaction(); if(installed.get()==null) throw new AgentAdmissionException(AgentAdmissionException.Kind.MISSING,false); assertThat((String)call.getArgument(1)).isEqualTo(installed.get()); return receipt(installed.get()); });
        worker.tick(); assertThat(admissions.view(id).status()).isEqualTo("unknown");
        jdbc.update("UPDATE deployment_admission_job SET available_at=clock_timestamp() WHERE revision_id=?",admissions.view(id).deploymentRevisionId());
        worker.tick(); assertThat(admissions.view(id).status()).isEqualTo("ready");
        verify(hosts,times(1)).put(eq(runtimeId),anyString());
    }
    @Test void retryIsIdempotentAndNeverChangesBundleOrCreatesRuns() throws Exception {
        UUID id=id(deploy("retry")); String original=mapper.state(id).bundleCanonical();
        when(hosts.put(eq(runtimeId),anyString())).thenThrow(new AgentAdmissionException(AgentAdmissionException.Kind.REJECTED,false));
        worker.tick(); assertThat(admissions.view(id).status()).isEqualTo("rejected");
        assertNoRunSideEffects(id,409);
        for(int i=0;i<2;i++) postJson("/api/v1/deployments/"+id+"/admission/retry",json.createObjectNode(),null,200);
        assertThat(admissions.view(id).status()).isEqualTo("pending");
        assertThat(mapper.state(id).bundleCanonical()).isEqualTo(original);
        when(hosts.put(eq(runtimeId),anyString())).thenAnswer(call->new AgentHostGateway.Installation(false,receipt(call.getArgument(1))));
        worker.tick(); assertThat(admissions.view(id).status()).isEqualTo("ready");
        postJson("/api/v1/deployments/"+id+"/admission/retry",json.createObjectNode(),null,200);
        assertThat(admissions.view(id).status()).isEqualTo("ready");
    }
    @Test void invalidReceiptOrChangedAuthorityCannotBecomeOrUseReady() throws Exception {
        UUID id=id(deploy("receipt"));
        when(hosts.put(eq(runtimeId),anyString())).thenAnswer(call->{ var wrong=(ObjectNode)receipt(call.getArgument(1)); wrong.put("hostStateLineageId",UUID.randomUUID().toString()); return new AgentHostGateway.Installation(true,wrong); });
        worker.tick(); assertThat(admissions.view(id).status()).isEqualTo("unknown");
        admissions.retry(id);
        when(hosts.put(eq(runtimeId),anyString())).thenAnswer(call->new AgentHostGateway.Installation(true,receipt(call.getArgument(1))));
        worker.tick(); assertThat(admissions.view(id).status()).isEqualTo("ready");
        when(authority.authority(runtimeId)).thenReturn(new ManagedRuntimeAuthority.Binding(binding.endpoint(),UUID.randomUUID(),binding.codeDigests()));
        assertNoRunSideEffects(id,409);
    }
    @Test void boundedRetriesStopAndRetryReusesRevision() throws Exception {
        UUID id=id(deploy("bounded")); UUID revision=admissions.view(id).deploymentRevisionId();
        when(hosts.get(eq(runtimeId),anyString())).thenThrow(new AgentAdmissionException(AgentAdmissionException.Kind.UNAVAILABLE,false));
        for(int i=1;i<=5;i++) {
            worker.tick(); assertThat(admissions.view(id).attempts()).isEqualTo(i);
            if(i<5) jdbc.update("UPDATE deployment_admission_job SET available_at=clock_timestamp() WHERE revision_id=?",revision);
        }
        assertThat(worker.tick()).isEqualTo(DeploymentAdmissionWorker.Outcome.IDLE);
        admissions.retry(id);
        assertThat(admissions.view(id).deploymentRevisionId()).isEqualTo(revision);
        assertThat(admissions.view(id).status()).isEqualTo("pending");
    }
    @Test void newRunWaitsForAdmissionLockThenSeesCommittedUnknown() throws Exception {
        UUID id=id(deploy("atomic-gate")); worker.tick(); UUID revision=admissions.view(id).deploymentRevisionId();
        CountDownLatch locked=new CountDownLatch(1),release=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(2)) {
            var change=pool.submit(()->new TransactionTemplate(transactions).execute(status->{
                mapper.lockStatus(revision); locked.countDown();
                try { assertThat(release.await(5,TimeUnit.SECONDS)).isTrue(); } catch(InterruptedException interrupted) { throw new RuntimeException(interrupted); }
                jdbc.update("UPDATE deployment_admission_job SET status='UNKNOWN',receipt_canonical=NULL WHERE revision_id=?",revision); return null;
            }));
            assertThat(locked.await(5,TimeUnit.SECONDS)).isTrue();
            var run=pool.submit(()->postJson("/api/v1/runs",json.createObjectNode().put("deploymentId",id.toString()).set("input",json.createObjectNode()),UUID.randomUUID().toString(),409));
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(3)).untilAsserted(()->
                    assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type='Lock' AND query LIKE 'SELECT status FROM deployment_admission_job%'",Long.class)).isOne());
            release.countDown(); change.get(5,TimeUnit.SECONDS); run.get(5,TimeUnit.SECONDS);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM platform_run WHERE deployment_revision_id=?",Long.class,revision)).isZero();
        } finally { release.countDown(); }
    }
    @Test void runWaitingOnPendingAdmissionUsesFreshCommittedReadyReceipt() throws Exception {
        UUID id=id(deploy("pending-to-ready"));
        var work=admissions.claim(UUID.randomUUID(),90).orElseThrow();
        CountDownLatch locked=new CountDownLatch(1),release=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(2)) {
            var change=pool.submit(()->new TransactionTemplate(transactions).execute(status->{
                mapper.lockStatus(work.revisionId()); locked.countDown();
                try { assertThat(release.await(5,TimeUnit.SECONDS)).isTrue(); }
                catch(InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new RuntimeException(interrupted); }
                assertThat(admissions.ready(work,receipt(work.canonical()))).isTrue(); return null;
            }));
            assertThat(locked.await(5,TimeUnit.SECONDS)).isTrue();
            var run=pool.submit(()->postJson("/api/v1/runs",json.createObjectNode().put("deploymentId",id.toString())
                    .set("input",json.createObjectNode()),UUID.randomUUID().toString(),201));
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(3)).untilAsserted(()->
                    assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type='Lock' AND query LIKE 'SELECT status FROM deployment_admission_job%'",Long.class)).isOne());
            release.countDown(); change.get(5,TimeUnit.SECONDS);
            assertThat(run.get(5,TimeUnit.SECONDS).path("deploymentRevisionId").asText()).isEqualTo(work.revisionId().toString());
        } finally { release.countDown(); }
    }
    @Test void commandReplayRereadsCachedAbsenceAfterAnotherTransactionCommits() throws Exception {
        ObjectNode body=request("cached-miss"); String key=UUID.randomUUID().toString();
        CountDownLatch missed=new CountDownLatch(1),committed=new CountDownLatch(1);
        try(var pool=Executors.newSingleThreadExecutor()) {
            var reread=pool.submit(()->new TransactionTemplate(transactions).execute(status->{
                assertThat(mapper.command("local-developer",key)).isNull(); missed.countDown();
                try { assertThat(committed.await(5,TimeUnit.SECONDS)).isTrue(); }
                catch(InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new RuntimeException(interrupted); }
                return admissions.replay("local-developer",key,WeaverCanonicalJson.digest(body)).orElseThrow();
            }));
            assertThat(missed.await(5,TimeUnit.SECONDS)).isTrue();
            JsonNode created=postJson("/api/v1/deployments",body,key,201); committed.countDown();
            assertThat(reread.get(5,TimeUnit.SECONDS).id()).isEqualTo(id(created));
        } finally { committed.countDown(); }
    }
    @Test void workerSelfInvocationRejectsActualTransactionBeforeClaimOrNetwork() throws Exception {
        UUID id=id(deploy("transaction-guard")); clearInvocations(hosts);
        var direct=new DeploymentAdmissionWorker(admissions,hosts,authority,releases,java.time.Clock.systemUTC(),true);
        assertThatThrownBy(()->new TransactionTemplate(transactions).execute(status->{ direct.scheduled(); return null; }))
                .isInstanceOf(IllegalStateException.class).hasMessage("Admission network exchanges cannot join a transaction");
        assertThat(admissions.view(id).attempts()).isZero(); verifyNoInteractions(hosts);
    }
    @Test void selectedDifferentRevisionCannotInheritPriorReadyAdmission() throws Exception {
        UUID id=id(deploy("selected-revision")); worker.tick();
        UUID other=UUID.randomUUID();
        jdbc.update("INSERT INTO deployment_revision(id,deployment_id,revision,agent_version_id,runtime_id,configuration,created_at) VALUES(?,?,2,?,?,'{}'::jsonb,now())",
                other,id,versionId,runtimeId);
        assertThatThrownBy(() -> jdbc.update("UPDATE deployment SET active_revision_id=? WHERE id=?",other,id))
                .isInstanceOf(org.springframework.jdbc.UncategorizedSQLException.class)
                .hasMessageContaining("managed deployment active revision is immutable");
    }
    @Test void strictBodiesAndHeadersRejectBeforeHostCalls() throws Exception {
        String valid=request("strict").toString();
        clearInvocations(hosts);
        for(String body:List.of(valid.replace("\"configuration\":", "\"name\":\"secret-duplicate\",\"configuration\":"),
                valid.replace("\"policyId\":", "\"policyId\":\"secret-duplicate\",\"policyId\":"),
                valid.substring(0,valid.length()-1)+",\"secret-extra\":true}",valid+" {}",
                valid.replace("\"policyVersion\":1","\"policyVersion\":1.5"))) {
            var response=mvc.perform(post("/api/v1/deployments").header("Authorization","Bearer deployment-user-fixture")
                    .header("Idempotency-Key",UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON).content(body)).andReturn().getResponse();
            assertThat(response.getStatus()).isEqualTo(400);
            assertThat(response.getContentAsString()).contains("deployment-invalid-request").doesNotContain("secret-");
        }
        var duplicate=mvc.perform(post("/api/v1/deployments").header("Authorization","Bearer deployment-user-fixture")
                .header("Idempotency-Key","one","two").contentType(MediaType.APPLICATION_JSON).content(valid)).andReturn().getResponse();
        assertThat(duplicate.getStatus()).isEqualTo(400);
        for(var request:List.of(
                post("/api/v1/deployments").contentType(MediaType.APPLICATION_JSON).content(new byte[]{(byte)0xc3,0x28}),
                post("/api/v1/deployments").contentType("application/json;charset=iso-8859-1").content(valid),
                post("/api/v1/deployments").contentType(MediaType.APPLICATION_JSON).header("Content-Encoding","gzip").content(valid),
                post("/api/v1/deployments").contentType(MediaType.APPLICATION_JSON).content(" ".repeat(WeaverCanonicalJson.MAX_BYTES+1)))) {
            var response=mvc.perform(request.header("Authorization","Bearer deployment-user-fixture")
                    .header("Idempotency-Key",UUID.randomUUID().toString())).andReturn().getResponse();
            assertThat(response.getStatus()).isEqualTo(400);
            assertThat(response.getContentAsString()).contains("deployment-invalid-request");
        }
        verifyNoInteractions(hosts);
    }
    @Test void admissionEndpointsRequirePlatformUserAndOmitAbsentReceipt() throws Exception {
        UUID id=id(deploy("permissions"));
        assertThat(getJson(id).has("receipt")).isFalse();
        assertThat(getJson(id).has("reasonCode")).isFalse();
        assertThat(getJson(id).has("observedAt")).isFalse();
        clearInvocations(hosts);
        assertThat(mvc.perform(get("/api/v1/deployments/"+id+"/admission")).andReturn().getResponse().getStatus()).isEqualTo(403);
        assertThat(mvc.perform(get("/api/v1/deployments/"+id+"/admission").header("Authorization","Bearer deployment-runtime-fixture"))
                .andReturn().getResponse().getStatus()).isEqualTo(403);
        assertThat(mvc.perform(post("/api/v1/deployments/"+id+"/admission/retry").header("Authorization","Bearer deployment-runtime-fixture"))
                .andReturn().getResponse().getStatus()).isEqualTo(403);
        assertThat(mvc.perform(get("/api/v1/deployments/"+UUID.randomUUID()+"/admission").header("Authorization","Bearer deployment-user-fixture"))
                .andReturn().getResponse().getStatus()).isEqualTo(404);
        verifyNoInteractions(hosts);
    }
    @Test void persistedMalformedReceiptIsSanitizedAndBlocksNewRun() throws Exception {
        UUID id=id(deploy("corrupt-receipt")); worker.tick();
        jdbc.update("UPDATE deployment_admission_job SET receipt_canonical=? WHERE revision_id=?",
                "{\"hostStateLineageId\":\"private-corrupt-uuid\"}",admissions.view(id).deploymentRevisionId());
        var response=mvc.perform(get("/api/v1/deployments/"+id+"/admission").header("Authorization","Bearer deployment-user-fixture"))
                .andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getContentAsString()).contains("deployment-state-integrity").doesNotContain("private-corrupt-uuid");
        assertNoRunSideEffects(id,503);
    }
    @Test void workerExplicitlyDiscardsExpiredObservation() throws Exception {
        UUID id=id(deploy("stale-worker"));
        when(hosts.put(eq(runtimeId),anyString())).thenAnswer(call->{
            assertNoTransaction();
            jdbc.update("UPDATE deployment_admission_job SET lease_expires_at=clock_timestamp()-INTERVAL '1 second' WHERE revision_id=?",admissions.view(id).deploymentRevisionId());
            return new AgentHostGateway.Installation(true,receipt(call.getArgument(1)));
        });
        assertThat(worker.tick()).isEqualTo(DeploymentAdmissionWorker.Outcome.STALE);
        assertThat(admissions.view(id).status()).isEqualTo("pending");
    }
    @Test void failedAuditAndMissingJobAtCommitRollbackAllNewRows() throws Exception {
        UUID original=id(deploy("rollback-fixture"));
        ObjectNode bundle=(ObjectNode)WeaverCanonicalJson.parse(mapper.state(original).bundleCanonical());
        UUID revision=UUID.randomUUID(); bundle.put("deploymentRevisionId",revision.toString()); bundle.remove("requestDigest");
        bundle.put("requestDigest",WeaverCanonicalJson.digest(bundle));
        var failedAudit=mock(io.ecochain.weaver.platform.domain.repository.AuditRepository.class);
        doThrow(new IllegalStateException("synthetic audit failure")).when(failedAudit).append(any(),any(),any(),any(),any(),any(),any());
        var failing=new io.ecochain.weaver.platform.infrastructure.persistence.repository.MyBatisDeploymentAdmissions(
                mapper,publications,platform,failedAudit,authority,
                java.time.Clock.systemUTC(),UUID::randomUUID);
        String key=UUID.randomUUID().toString(); var tx=new TransactionTemplate(transactions);
        long audit=jdbc.queryForObject("SELECT count(*) FROM audit_record",Long.class);
        long outbox=jdbc.queryForObject("SELECT count(*) FROM outbox_event",Long.class);
        assertThatThrownBy(()->tx.execute(status->failing.create("local-user",key,PublicationFixtures.CODE,"audit-rollback",
                versionId,runtimeId,revision,binding.endpoint().toString(),bundle,null))).hasMessage("synthetic audit failure");
        assertThat(mapper.command("local-user",key)).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM deployment_revision WHERE id=?",Long.class,revision)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM deployment WHERE name='audit-rollback'",Long.class)).isZero();
        UUID incomplete=UUID.randomUUID();
        assertThatThrownBy(()->tx.execute(status->{
            platform.createDeployment(incomplete,revision,"missing-job",versionId,runtimeId,"{}",null,java.time.Instant.now());
            return mapper.insertBundle(revision,incomplete,versionId,runtimeId,binding.endpoint().toString(),
                    WeaverCanonicalJson.serialize(bundle),bundle.path("requestDigest").asText());
        })).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(mapper.deployment(incomplete)).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM deployment_admission_bundle WHERE revision_id=?",Long.class,revision)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_record",Long.class)).isEqualTo(audit);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_event",Long.class)).isEqualTo(outbox);
    }
    @Test void legacyDeploymentKeepsArbitraryNumericConfigurationAndHasNoAdmission() throws Exception {
        UUID agent=UUID.fromString(postJson("/api/v1/agents",json.createObjectNode().put("name",UUID.randomUUID().toString()).put("owner","legacy"),null,201).path("id").asText());
        JsonNode version=postJson("/api/v1/agents/"+agent+"/versions",json.createObjectNode().put("version","v1")
                .put("artifactUri","file:///offline/sample").put("digest",PublicationFixtures.CODE).set("manifest",json.createObjectNode()),null,201);
        var body=request("legacy"); body.put("agentVersionId",version.path("id").asText());
        body.set("configuration",json.createObjectNode().put("temperature",0.75));
        UUID id=id(postJson("/api/v1/deployments",body,null,201));
        assertThat(mvc.perform(get("/api/v1/deployments/"+id+"/admission").header("Authorization","Bearer deployment-user-fixture"))
                .andReturn().getResponse().getStatus()).isEqualTo(404);
        postJson("/api/v1/runs",json.createObjectNode().put("deploymentId",id.toString()).set("input",json.createObjectNode()),UUID.randomUUID().toString(),201);
    }
    private JsonNode deploy(String name) throws Exception { return postJson("/api/v1/deployments",request(name),UUID.randomUUID().toString(),201); }
    private ObjectNode request(String name) {
        ObjectNode body=json.createObjectNode().put("name",name+"-"+UUID.randomUUID()).put("agentVersionId",versionId.toString()).put("runtimeId",runtimeId.toString());
        return body.set("configuration",catalog.path("compositions").get(0).path("policies").get(0).deepCopy());
    }
    private org.springframework.test.web.servlet.MvcResult rawPost(JsonNode body,String key) throws Exception {
        return mvc.perform(post("/api/v1/deployments").header("Authorization","Bearer deployment-user-fixture").header("Idempotency-Key",key)
                .contentType(MediaType.APPLICATION_JSON).content(body.toString())).andReturn();
    }
    private JsonNode postJson(String path,JsonNode body,String key,int status) throws Exception {
        var request=post(path).header("Authorization","Bearer deployment-user-fixture").contentType(MediaType.APPLICATION_JSON).content(body.toString());
        if(key!=null) request.header("Idempotency-Key",key);
        var response=mvc.perform(request).andReturn().getResponse();
        assertThat(response.getStatus()).describedAs("%s: %s",path,response.getContentAsString()).isEqualTo(status);
        return json.readTree(response.getContentAsString());
    }
    private ObjectNode getJson(UUID id) throws Exception {
        var response=mvc.perform(get("/api/v1/deployments/"+id+"/admission").header("Authorization","Bearer deployment-user-fixture")).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(200); return (ObjectNode)json.readTree(response.getContentAsString());
    }
    private void assertNoRunSideEffects(UUID id,int status) throws Exception {
        long before=jdbc.queryForObject("SELECT count(*) FROM platform_run",Long.class);
        long outbox=jdbc.queryForObject("SELECT count(*) FROM outbox_event",Long.class);
        long audit=jdbc.queryForObject("SELECT count(*) FROM audit_record",Long.class);
        postJson("/api/v1/runs",json.createObjectNode().put("deploymentId",id.toString()).set("input",json.createObjectNode()),UUID.randomUUID().toString(),status);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM platform_run",Long.class)).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_event",Long.class)).isEqualTo(outbox);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_record",Long.class)).isEqualTo(audit);
    }
    private static UUID id(JsonNode deployment) { return UUID.fromString(deployment.path("id").asText()); }
    private static JsonNode receipt(String canonical) {
        ObjectNode receipt=(ObjectNode)WeaverCanonicalJson.parse(canonical); receipt.remove("artifactDocumentCanonical");
        receipt.set("hostStateLineageId",receipt.remove("expectedHostStateLineageId")); receipt.put("admittedAt","2026-09-06T00:00:00.000Z"); return receipt;
    }
    private static void assertNoTransaction() { assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse(); }
}
