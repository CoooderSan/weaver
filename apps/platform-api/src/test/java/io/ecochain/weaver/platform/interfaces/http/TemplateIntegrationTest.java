package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.ecochain.weaver.platform.application.publication.*;
import io.ecochain.weaver.platform.application.template.TemplateRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** Real isolated PostgreSQL and HTTP/security; trusted catalog is mocked, never executes tools. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
@Testcontainers
class TemplateIntegrationTest {
    @Container static final PostgreSQLContainer<?> POSTGRES=new PostgreSQLContainer<>("postgres:16-alpine")
            ;
    @DynamicPropertySource static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url",POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username",POSTGRES::getUsername);
        registry.add("spring.datasource.password",POSTGRES::getPassword);
        registry.add("weaver.platform.local.user-token",()->"template-user-fixture");
        registry.add("weaver.platform.local.runtime-token",()->"template-runtime-fixture");
        registry.add("weaver.platform.local.platform-token",()->"template-platform-fixture");
        registry.add("weaver.platform.dispatcher.enabled",()->"false");
    }
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    @MockitoSpyBean TemplateRepository repository;
    @MockitoSpyBean io.ecochain.weaver.platform.domain.repository.AuditRepository audits;
    @MockitoBean AgentHostGateway hosts;
    UUID runtimeId;
    ObjectNode catalog;
    String base="/api/v1/agent-templates";

    @BeforeEach void setup() throws Exception {
        var runtime=call(post("/api/v1/runtimes").content("""
            {"name":"template-%s","adapterVersion":"1","endpoint":"http://127.0.0.1:1",
             "capabilities":[],"studio":{"enabled":false,"sessionDeepLink":"none"}}
            """.formatted(UUID.randomUUID())),201);
        runtimeId=UUID.fromString(runtime.path("id").asText()); catalog=PublicationFixtures.catalog(runtimeId);
        doAnswer(invocation->{ assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse(); return catalog.deepCopy(); })
                .when(hosts).catalog(runtimeId);
    }
    @Test void durableDraftsImmutableVersionsAndReplayAfterEditsAndHostOutage() throws Exception {
        String key=key(); ObjectNode create=draft("first 中文");
        JsonNode first=call(post(base).header("Idempotency-Key",key).content(create.toString()),201);
        String id=first.path("id").asText();
        assertThat(call(get(base+"/"+id),200)).isEqualTo(first);
        assertThat(call(post(base).header("Idempotency-Key",key).content(create.toString()),200)).isEqualTo(first);
        String publishKey=key(); ObjectNode publication=publication(1,"v1");
        JsonNode v1=call(post(base+"/"+id+"/publications").header("Idempotency-Key",publishKey).content(publication.toString()),201);
        ObjectNode save=draft("second").put("expectedRevision",1); String saveKey=key();
        JsonNode second=call(put(base+"/"+id+"/draft").header("Idempotency-Key",saveKey).content(save.toString()),200);
        assertThat(second.path("draftRevision").asInt()).isEqualTo(2);
        JsonNode v2=call(post(base+"/"+id+"/publications").header("Idempotency-Key",key()).content(publication(2,"v2").toString()),201);
        assertThat(v2.path("digest")).isNotEqualTo(v1.path("digest"));
        call(put(base+"/"+id+"/draft").header("Idempotency-Key",key()).content(draft("third").put("expectedRevision",2).toString()),200);
        doThrow(new AgentAdmissionException(AgentAdmissionException.Kind.UNAVAILABLE,false)).when(hosts).catalog(runtimeId);
        clearInvocations(hosts);
        assertThat(call(post(base+"/"+id+"/publications").header("Idempotency-Key",publishKey).content(publication.toString()),200)).isEqualTo(v1);
        assertThat(call(put(base+"/"+id+"/draft").header("Idempotency-Key",saveKey).content(save.toString()),200)).isEqualTo(second);
        assertThat(call(post(base).header("Idempotency-Key",key).content(create.toString()),200)).isEqualTo(first);
        assertThat(call(get(base+"/"+id+"/versions/"+v1.path("id").asText()),200)).isEqualTo(v1);
        verifyNoInteractions(hosts);
        assertThat(count("agent_template_version","template_id",id)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM platform_run",Integer.class)).isZero();
    }
    @Test void fixedPresetRejectsTemplatePublicationWithoutWritesAndPreservesReplay() throws Exception {
        String id=call(post(base).header("Idempotency-Key",key()).content(draft("离线 fixture / report").toString()),201).path("id").asText();
        String publishKey=key(); ObjectNode request=publication(1,"v1");
        JsonNode first=call(post(base+"/"+id+"/publications").header("Idempotency-Key",publishKey).content(request.toString()),201);
        ((ObjectNode) catalog.path("compositions").get(0)).put("publicationMode","prebuilt-only");
        catalog.remove("catalogDigest"); catalog.put("catalogDigest",WeaverCanonicalJson.digest(catalog));
        int commands=jdbc.queryForObject("SELECT count(*) FROM agent_template_command",Integer.class);
        int results=jdbc.queryForObject("SELECT count(*) FROM agent_template_command_result",Integer.class);
        int audits=jdbc.queryForObject("SELECT count(*) FROM audit_record",Integer.class);
        assertCode(call(post(base+"/"+id+"/publications").header("Idempotency-Key",key()).content(publication(1,"v2").toString()),422),"template-source-not-approved");
        assertThat(count("agent_template_version","template_id",id)).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_template_command",Integer.class)).isEqualTo(commands);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_template_command_result",Integer.class)).isEqualTo(results);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_record",Integer.class)).isEqualTo(audits);
        assertThat(call(post(base+"/"+id+"/publications").header("Idempotency-Key",publishKey).content(request.toString()),200)).isEqualTo(first);
    }

    @Test void optimisticConcurrencyIdempotencyConflictsAndLabelsAreControlled() throws Exception {
        String id=create();
        ObjectNode save=draft("new").put("expectedRevision",1); String key=key();
        call(put(base+"/"+id+"/draft").header("Idempotency-Key",key).content(save.toString()),200);
        assertCode(call(put(base+"/"+id+"/draft").header("Idempotency-Key",key()).content(save.toString()),409),"template-revision-conflict");
        save.put("name","changed");
        assertCode(call(put(base+"/"+id+"/draft").header("Idempotency-Key",key).content(save.toString()),409),"template-idempotency-conflict");
        call(post(base+"/"+id+"/publications").header("Idempotency-Key",key()).content(publication(2,"v1").toString()),201);
        assertCode(call(post(base+"/"+id+"/publications").header("Idempotency-Key",key()).content(publication(2,"v1").toString()),409),"template-version-conflict");
        assertThat(count("agent_template_command_result","template_id",id)).isEqualTo(3);
    }
    @Test void strictWireAndDraftGrammarRejectBeforePersistence() throws Exception {
        int before=jdbc.queryForObject("SELECT count(*) FROM agent_template",Integer.class);
        for(String body:List.of("{}",draft("ok").toString().replace("\"name\":","\"name\":\"duplicate\",\"name\":"),
                draft("ok").put("extra",true).toString(),draft("ok").toString()+" {}",
                draft("ok").put("name","\n").toString(),draft("ok").put("name","x".repeat(161)).toString(),
                draft("ok").toString().replace("\"type\":\"string\"","\"type\":\"number\""),
                draft("ok").toString().replace("\"type\":\"string\"","\"type\":\"integer\",\"enum\":[9007199254740992]"),
                draft("\u00a0\ufeff").toString(),draft("ok").toString().replace("\"first\"","\"\\ud800\""))) {
            assertCode(call(post(base).header("Idempotency-Key",key()).content(body),400),"template-invalid-request");
        }
        call(post(base).content(draft("ok").toString()),400);
        call(post(base).header("Idempotency-Key","a","b").content(draft("ok").toString()),400);
        call(post(base).header("Idempotency-Key",key()).header("Content-Encoding","gzip").content(draft("ok").toString()),400);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_template",Integer.class)).isEqualTo(before);
        verifyNoInteractions(hosts);
    }
    @Test void catalogApprovalErrorsDoNotCommitAndNeverInstall() throws Exception {
        String id=create(); ObjectNode stale=publication(1,"v1").put("catalogDigest","sha256:"+"b".repeat(64));
        assertCode(call(post(base+"/"+id+"/publications").header("Idempotency-Key",key()).content(stale.toString()),409),"template-catalog-stale");
        ObjectNode unsupported=draft("prompt").put("expectedRevision",1);
        ((ObjectNode)unsupported.path("draft").path("definition")).putArray("tools").add("unapproved");
        call(put(base+"/"+id+"/draft").header("Idempotency-Key",key()).content(unsupported.toString()),200);
        assertCode(call(post(base+"/"+id+"/publications").header("Idempotency-Key",key()).content(publication(2,"v1").toString()),422),"template-source-not-approved");
        assertThat(count("agent_template_version","template_id",id)).isZero();
        verify(hosts,times(2)).catalog(runtimeId); verifyNoMoreInteractions(hosts);
    }
    @Test void sameKeyConcurrentCreateAndPublicationCommitOneResult() throws Exception {
        String key=key(); String body=draft("concurrent").toString();
        try(var pool=Executors.newFixedThreadPool(2)) {
            var a=pool.submit(()->callStatus(post(base).header("Idempotency-Key",key).content(body)));
            var b=pool.submit(()->callStatus(post(base).header("Idempotency-Key",key).content(body)));
            var ar=a.get(15,TimeUnit.SECONDS); var br=b.get(15,TimeUnit.SECONDS);
            assertThat(List.of(ar.status(),br.status())).containsExactlyInAnyOrder(200,201);
            assertThat(ar.value()).isEqualTo(br.value());
            String id=ar.value().path("id").asText(); String pubKey=key(); String pub=publication(1,"v1").toString();
            var x=pool.submit(()->callStatus(post(base+"/"+id+"/publications").header("Idempotency-Key",pubKey).content(pub)));
            var y=pool.submit(()->callStatus(post(base+"/"+id+"/publications").header("Idempotency-Key",pubKey).content(pub)));
            var xr=x.get(15,TimeUnit.SECONDS); var yr=y.get(15,TimeUnit.SECONDS);
            assertThat(List.of(xr.status(),yr.status())).containsExactlyInAnyOrder(200,201);
            assertThat(xr.value()).isEqualTo(yr.value()); assertThat(count("agent_template_version","template_id",id)).isEqualTo(1);
        }
    }
    @Test void cachedMissThenConcurrentCommitThenHostFailureReplays() throws Exception {
        String id=create(); String key=key(); String body=publication(1,"v1").toString();
        var entered=new CountDownLatch(1); var release=new CountDownLatch(1);
        doAnswer(invocation->{
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            if(Thread.currentThread().getName().equals("template-delayed")) {
                entered.countDown(); assertThat(release.await(15,TimeUnit.SECONDS)).isTrue();
                throw new AgentAdmissionException(AgentAdmissionException.Kind.UNAVAILABLE,false);
            }
            return catalog.deepCopy();
        }).when(hosts).catalog(runtimeId);
        try(var pool=Executors.newSingleThreadExecutor(r->new Thread(r,"template-delayed"))) {
            var delayed=pool.submit(()->call(post(base+"/"+id+"/publications").header("Idempotency-Key",key).content(body),200));
            try {
                assertThat(entered.await(10,TimeUnit.SECONDS)).isTrue();
                JsonNode committed=call(post(base+"/"+id+"/publications").header("Idempotency-Key",key).content(body),201);
                release.countDown(); assertThat(delayed.get(15,TimeUnit.SECONDS)).isEqualTo(committed);
            } finally { release.countDown(); }
        }
    }
    @Test void concurrentPublicationThenEditReplaysBeforeRevisionConflict() throws Exception {
        String id=create(); String key=key(); String body=publication(1,"race").toString();
        var entered=new CountDownLatch(1); var release=new CountDownLatch(1);
        doAnswer(invocation->{
            if(Thread.currentThread().getName().equals("template-preflight")) {
                entered.countDown(); assertThat(release.await(15,TimeUnit.SECONDS)).isTrue();
            }
            return invocation.callRealMethod();
        }).when(repository).get(UUID.fromString(id));
        try(var pool=Executors.newSingleThreadExecutor(r->new Thread(r,"template-preflight"))) {
            var delayed=pool.submit(()->call(post(base+"/"+id+"/publications").header("Idempotency-Key",key).content(body),200));
            try {
                assertThat(entered.await(10,TimeUnit.SECONDS)).isTrue();
                JsonNode committed=call(post(base+"/"+id+"/publications").header("Idempotency-Key",key).content(body),201);
                call(put(base+"/"+id+"/draft").header("Idempotency-Key",key()).content(draft("edited").put("expectedRevision",1).toString()),200);
                release.countDown(); assertThat(delayed.get(15,TimeUnit.SECONDS)).isEqualTo(committed);
            } finally { release.countDown(); }
        }
    }
    @Test void immutableRowsAndIncompleteCommandConstraintsRejectSqlMutation() throws Exception {
        String id=create();
        JsonNode published=call(post(base+"/"+id+"/publications").header("Idempotency-Key",key()).content(publication(1,"v1").toString()),201);
        for(String table:List.of("agent_template_version","agent_template_command_result","agent_template_command")) {
            assertThatThrownBy(()->jdbc.update("DELETE FROM "+table)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        }
        assertThatThrownBy(()->jdbc.update("UPDATE agent_template SET name='bad' WHERE id=?",UUID.fromString(id)))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(()->jdbc.update("INSERT INTO agent_template_command(principal,operation,idempotency_key,request_hash,result_id) VALUES('p','template.publish',? ,?,?)",
                key(),PublicationFixtures.CODE,UUID.randomUUID())).isInstanceOf(org.springframework.dao.DataAccessException.class);
        for(String response:List.of("{}","{\"id\":\""+UUID.randomUUID()+"\"}")) {
            UUID resultId=UUID.randomUUID(); String corruptKey=key();
            var request=io.ecochain.weaver.platform.application.template.TemplateRequest.parse(UUID.fromString(id),"template.save",draft("bad").put("expectedRevision",1).toString());
            jdbc.update("INSERT INTO agent_template_command_result(id,template_id,operation,response_canonical) VALUES(?,?,'template.save',?)",resultId,UUID.fromString(id),response);
            jdbc.update("INSERT INTO agent_template_command(principal,operation,idempotency_key,request_hash,result_id) VALUES('local-developer','template.save',?,?,?)",corruptKey,request.hash(),resultId);
            assertCode(call(put(base+"/"+id+"/draft").header("Idempotency-Key",corruptKey).content(draft("bad").put("expectedRevision",1).toString()),503),"template-state-integrity");
        }
        assertThat(call(get(base+"/"+id+"/versions/"+published.path("id").asText()),200)).isEqualTo(published);
    }
    @Test void inconsistentVersionDeclarationFailsClosedOnReadAndReplay() throws Exception {
        String id=create();
        JsonNode valid=call(post(base+"/"+id+"/publications").header("Idempotency-Key",key()).content(publication(1,"good").toString()),201);
        new TransactionTemplate(transactions).executeWithoutResult(status->{
            try {
                UUID corruptId=UUID.randomUUID(); ObjectNode corrupt=((ObjectNode)valid).deepCopy();
                corrupt.put("id",corruptId.toString()).put("version","corrupt");
                ((ObjectNode)corrupt.path("draft").path("definition")).put("prompt","tampered declaration");
                jdbc.update("INSERT INTO agent_template_version(id,template_id,version,response_canonical,document_canonical,digest,runtime_id,created_at) SELECT ?,template_id,'corrupt',?,document_canonical,digest,runtime_id,created_at FROM agent_template_version WHERE id=?",corruptId,WeaverCanonicalJson.serialize(corrupt),UUID.fromString(valid.path("id").asText()));
                assertCode(call(get(base+"/"+id+"/versions/"+corruptId),503),"template-state-integrity");
                assertCode(call(get(base+"/"+id+"/versions"),503),"template-state-integrity");
                UUID resultId=UUID.randomUUID(); String replayKey=key();
                jdbc.update("INSERT INTO agent_template_command_result(id,template_id,version_id,operation,response_canonical) VALUES(?,?,?,'template.publish',?)",resultId,UUID.fromString(id),corruptId,WeaverCanonicalJson.serialize(corrupt));
                jdbc.update("INSERT INTO agent_template_command(principal,operation,idempotency_key,request_hash,result_id) VALUES('local-developer','template.publish',?,?,?)",replayKey,PublicationFixtures.CODE,resultId);
                assertThatThrownBy(()->repository.replay("local-developer","template.publish",replayKey,PublicationFixtures.CODE)).isInstanceOf(io.ecochain.weaver.platform.application.template.TemplateException.class)
                        .satisfies(failure->assertThat(((io.ecochain.weaver.platform.application.template.TemplateException)failure).kind()).isEqualTo(io.ecochain.weaver.platform.application.template.TemplateException.Kind.STATE_INTEGRITY));
            } catch(Exception failure) { throw new AssertionError(failure); }
            finally { status.setRollbackOnly(); }
        });
    }
    @Test void malformedStoredDraftFailsClosedForDetailAndList() throws Exception {
        String id=create(); UUID uuid=UUID.fromString(id);
        String original=jdbc.queryForObject("SELECT draft_canonical FROM agent_template WHERE id=?",String.class,uuid);
        try {
            jdbc.update("UPDATE agent_template SET draft_revision=draft_revision+1,draft_canonical='{' WHERE id=?",uuid);
            assertCode(call(get(base+"/"+id),503),"template-state-integrity");
            assertCode(call(get(base),503),"template-state-integrity");
        } finally {
            jdbc.update("UPDATE agent_template SET draft_revision=draft_revision+1,draft_canonical=? WHERE id=?",original,uuid);
        }
    }
    @Test void auditFailureRollsBackDraftAndCommandAtomically() throws Exception {
        String id=create(); JsonNode original=call(get(base+"/"+id),200); String failedKey=key();
        doThrow(new IllegalStateException("fixture audit failure")).when(audits).append(any(),anyString(),eq("template.save"),anyString(),anyString(),anyString(),any());
        var request=io.ecochain.weaver.platform.application.template.TemplateRequest.parse(UUID.fromString(id),"template.save",draft("rollback").put("expectedRevision",1).toString());
        assertThatThrownBy(()->repository.write("local-developer","template.save",failedKey,UUID.fromString(id),request,null)).isInstanceOf(IllegalStateException.class);
        assertThat(call(get(base+"/"+id),200)).isEqualTo(original);
        assertThat(count("agent_template_command_result","template_id",id)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_template_command WHERE idempotency_key=?",Integer.class,failedKey)).isZero();
    }
    @Test void enclosingRollbackRollsBackDraftAndCommandAtomically() throws Exception {
        String id=create(); JsonNode original=call(get(base+"/"+id),200);
        // A rollback-only enclosing transaction proves command/draft/result enlist together.
        new TransactionTemplate(transactions).executeWithoutResult(status->{
            var request=io.ecochain.weaver.platform.application.template.TemplateRequest.parse(UUID.fromString(id),"template.save",draft("rollback").put("expectedRevision",1).toString());
            repository.write("local-developer","template.save",key(),UUID.fromString(id),request,null);
            status.setRollbackOnly();
        });
        assertThat(call(get(base+"/"+id),200)).isEqualTo(original);
        assertThat(count("agent_template_command_result","template_id",id)).isEqualTo(1);
    }
    @Test void postgresNulBoundaryRejectsDescriptionButPreservesCanonicalPrompt() throws Exception {
        assertCode(call(post(base).header("Idempotency-Key",key()).content(draft("valid").put("description","bad\0description").toString()),400),"template-invalid-request");
        JsonNode created=call(post(base).header("Idempotency-Key",key()).content(draft("prompt\0value").toString()),201);
        String id=created.path("id").asText();
        JsonNode published=call(post(base+"/"+id+"/publications").header("Idempotency-Key",key()).content(publication(1,"nul").toString()),201);
        assertThat(call(get(base+"/"+id+"/versions/"+published.path("id").asText()),200).path("draft").path("definition").path("prompt").asText()).isEqualTo("prompt\0value");
    }
    @Test void byteBudgetShortPagesPreserveEveryRowAndOversizedFirstItem() throws Exception {
        java.util.Set<String> expected=new java.util.HashSet<>(); String templateId=null;
        for(int index=0;index<18;index++) {
            JsonNode value=call(post(base).header("Idempotency-Key",key()).content(draft("x".repeat(63000)).toString()),201);
            templateId=value.path("id").asText(); expected.add(templateId);
        }
        for(int index=0;index<18;index++) call(post(base+"/"+templateId+"/publications").header("Idempotency-Key",key()).content(publication(1,"large-"+index).toString()),201);
        ObjectNode huge=draft("oversized");
        ((ObjectNode)huge.path("draft").path("definition").path("outputSchema")).putArray("enum").add("x".repeat(1_100_000));
        String hugeId=call(post(base).header("Idempotency-Key",key()).content(huge.toString()),201).path("id").asText(); expected.add(hugeId);
        JsonNode first=call(get(base).param("limit","100"),200);
        assertThat(first.path("items").size()).isEqualTo(1);
        assertThat(first.path("items").get(0).path("id").asText()).isEqualTo(hugeId);
        assertThat(first.path("nextCursor").isTextual()).isTrue();
        for(String path:List.of(base,base+"/"+templateId+"/versions")) {
            java.util.Set<String> seen=new java.util.HashSet<>(); String cursor=null; int pages=0;
            do {
                var request=get(path).param("limit","100"); if(cursor!=null) request.param("cursor",cursor);
                JsonNode page=call(request,200); assertThat(page.path("items").isEmpty()).isFalse();
                for(JsonNode item:page.path("items")) assertThat(seen.add(item.path("id").asText())).isTrue();
                cursor=page.path("nextCursor").isNull()?null:page.path("nextCursor").asText();
                assertThat(++pages).isLessThan(100);
            } while(cursor!=null);
            assertThat(pages).isGreaterThan(1);
            if(path.equals(base)) assertThat(seen).containsAll(expected); else assertThat(seen).hasSize(18);
        }
    }
    @Test void listPaginationAndVersionCursorAreDeterministicAndBound() throws Exception {
        String id=create(); create();
        JsonNode page=call(get(base).param("limit","1"),200);
        assertThat(page.path("items").size()).isEqualTo(1);
        String cursor=page.path("nextCursor").asText();
        JsonNode next=call(get(base).param("limit","1").param("cursor",cursor),200);
        assertThat(next.path("items").get(0).path("id")).isNotEqualTo(page.path("items").get(0).path("id"));
        call(get(base+"/"+id+"/versions").param("cursor",cursor),400);
        call(get(base).param("limit","101"),400); call(get(base).param("unknown","1"),400);
        call(get(base).param("limit","1","2"),400);
        call(get(base+"/"+UUID.randomUUID()),404);
    }
    @Test void anonymousAndRuntimeCannotReadOrMutateTemplates() throws Exception {
        String id=create(); clearInvocations(hosts);
        for(String token:List.of("","template-runtime-fixture","template-platform-fixture")) {
            for(var request:List.of(get(base),get(base+"/"+id),get(base+"/"+id+"/versions"),
                    post(base).content(draft("denied").toString()),
                    put(base+"/"+id+"/draft").content(draft("denied").put("expectedRevision",1).toString()),
                    post(base+"/"+id+"/publications").content(publication(1,"v1").toString()))) {
                request.contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key",key());
                if(!token.isEmpty()) request.header("Authorization","Bearer "+token);
                assertThat(mvc.perform(request).andReturn().getResponse().getStatus()).isEqualTo(403);
            }
        }
        verifyNoInteractions(hosts);
    }
    private ObjectNode draft(String prompt) {
        ObjectNode value=json.createObjectNode().put("name","first").put("description","");
        ObjectNode draft=value.putObject("draft").put("compositionId","fixture/v1").put("runtimeReleaseDigest",PublicationFixtures.CODE);
        draft.set("definition",PublicationFixtures.definition(prompt)); return value;
    }
    private ObjectNode publication(long revision,String version) {
        return json.createObjectNode().put("expectedRevision",revision).put("version",version)
                .put("runtimeId",runtimeId.toString()).put("catalogDigest",catalog.path("catalogDigest").asText());
    }
    private String create() throws Exception { return call(post(base).header("Idempotency-Key",key()).content(draft("initial").toString()),201).path("id").asText(); }
    private static String key() { return UUID.randomUUID().toString(); }
    private record Response(int status,JsonNode value) {}
    private Response callStatus(MockHttpServletRequestBuilder request) throws Exception {
        var result=mvc.perform(request.header("Authorization","Bearer template-user-fixture").contentType(MediaType.APPLICATION_JSON)).andReturn();
        var response=result.getResponse();
        return new Response(response.getStatus(),json.readTree(response.getContentAsString()));
    }
    private JsonNode call(MockHttpServletRequestBuilder request,int expected) throws Exception {
        var response=callStatus(request); assertThat(response.status()).withFailMessage("HTTP status mismatch: actual %s, code %s",response.status(),response.value().path("code").asText()).isEqualTo(expected); return response.value();
    }
    private void assertCode(JsonNode value,String code) { assertThat(value.path("code").asText()).isEqualTo(code); assertThat(value.toString()).doesNotContain("first 中文","password","SQLException"); }
    private int count(String table,String field,String id) { return jdbc.queryForObject("SELECT count(*) FROM "+table+" WHERE "+field+"=?",Integer.class,UUID.fromString(id)); }
}
