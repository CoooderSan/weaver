package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryStatePort;
import io.ecochain.weaver.platform.application.runtime.RuntimeBindingAuthority;
import io.ecochain.weaver.platform.application.runtime.RuntimeDispatchSnapshotPort;
import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionRequest;
import io.ecochain.weaver.platform.domain.model.AgentDefinition;
import io.ecochain.weaver.platform.domain.model.Deployment;
import io.ecochain.weaver.platform.domain.model.DeploymentRevision;
import io.ecochain.weaver.platform.domain.model.Run;
import io.ecochain.weaver.platform.domain.model.RunEvent;
import io.ecochain.weaver.platform.domain.model.RunStatus;
import io.ecochain.weaver.platform.domain.model.RuntimeResource;
import io.ecochain.weaver.platform.domain.model.StudioMetadata;
import io.ecochain.weaver.platform.application.invocation.RunBecameTerminal;
import io.ecochain.weaver.platform.application.invocation.RunEventsCommitted;
import io.ecochain.weaver.platform.domain.repository.PlatformRepository;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class JdbcPlatformRepository implements PlatformRepository, RuntimeRecoveryStatePort,
        RuntimeDispatchSnapshotPort {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final ApplicationEventPublisher events;

    /**
     * @param jdbc   平台主库
     * @param json   JSONB 读写
     * @param events 终态与事件提交通知；等待方和 SSE 在事务提交后收口
     */
    public JdbcPlatformRepository(JdbcTemplate jdbc, ObjectMapper json, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.json = json;
        this.events = events;
    }

    @Override
    public void insertAgent(AgentDefinition agent) {
        jdbc.update("INSERT INTO agent_definition(id,name,description,owner_id,created_at,updated_at) VALUES (?,?,?,?,?,?)",
                agent.id(), agent.name(), agent.description(), agent.owner(), at(agent.createdAt()), at(agent.createdAt()));
    }

    @Override
    public Optional<AgentDefinition> findAgent(UUID id) {
        return jdbc.query("SELECT * FROM agent_definition WHERE id=?", this::mapAgent, id).stream().findFirst();
    }

    @Override
    public List<AgentDefinition> listAgents() {
        return jdbc.query("SELECT * FROM agent_definition ORDER BY created_at DESC, id DESC", this::mapAgent);
    }

    @Override
    public Optional<Run> findRun(UUID id) {
        return jdbc.query("SELECT * FROM platform_run WHERE id=?", this::mapRun, id).stream().findFirst();
    }

    @Override
    public Optional<RuntimeRecoveryStatePort.RecoveryState> findRecoveryState(UUID runId) {
        return jdbc.query("SELECT id,runtime_id,COALESCE(execution_id,session_id) execution_id,status FROM platform_run WHERE id=?",
                (rs, row) -> new RuntimeRecoveryStatePort.RecoveryState(
                        rs.getObject("id", UUID.class), rs.getObject("runtime_id", UUID.class),
                        rs.getString("execution_id"), RunStatus.valueOf(rs.getString("status"))), runId)
                .stream().findFirst();
    }

    @Override
    public Optional<String> findRunResult(UUID id) {
        return jdbc.query("SELECT result::text FROM platform_run WHERE id=? AND result IS NOT NULL",
                (rs, row) -> rs.getString(1), id).stream().findFirst();
    }

    @Override
    public void insertRuntime(RuntimeResource runtime, String studioJson, String capabilitiesJson) {
        jdbc.update("""
                INSERT INTO runtime_registration(id,name,adapter_version,endpoint,capabilities,studio_metadata,
                  health,last_heartbeat_at,created_at,updated_at)
                VALUES (?,?,?,?,CAST(? AS jsonb),CAST(? AS jsonb),?,?,?,?)
                """, runtime.id(), runtime.name(), runtime.adapterVersion(), runtime.endpoint().toString(),
                capabilitiesJson, studioJson, runtime.health(), null, at(runtime.createdAt()), at(runtime.createdAt()));
    }

    @Override
    public Optional<RuntimeResource> findRuntime(UUID id) {
        return jdbc.query("SELECT * FROM runtime_registration WHERE id=?", this::mapRuntime, id).stream().findFirst();
    }

    @Override
    public List<RuntimeResource> listRuntimes() {
        return jdbc.query("SELECT * FROM runtime_registration ORDER BY created_at DESC, id DESC", this::mapRuntime);
    }

    @Override
    public boolean heartbeat(UUID runtimeId, String adapterVersion, String health,
                             String capabilitiesJson, Instant observedAt, Instant now) {
        return jdbc.update("""
                UPDATE runtime_registration SET adapter_version=?, health=?, capabilities=CAST(? AS jsonb),
                  last_heartbeat_at=?, updated_at=? WHERE id=?
                """, adapterVersion, health, capabilitiesJson, at(observedAt), at(now), runtimeId) == 1;
    }

    @Override
    public Deployment createDeployment(UUID deploymentId, UUID revisionId, String name,
                                       UUID agentVersionId, UUID runtimeId,
                                       String configurationJson, String mcpServersJson, Instant now) {
        jdbc.update("INSERT INTO deployment(id,name,created_at,updated_at) VALUES (?,?,?,?)",
                deploymentId, name, at(now), at(now));
        jdbc.update("""
                INSERT INTO deployment_revision(id,deployment_id,revision,agent_version_id,runtime_id,configuration,created_at)
                VALUES (?,?,1,?,?,CAST(? AS jsonb),?)
                """, revisionId, deploymentId, agentVersionId, runtimeId, configurationJson, at(now));
        // sibling mcpServers：与 Revision 同事务写入 companion 表，避免污染 exact-4 configuration
        if (mcpServersJson != null && !mcpServersJson.isBlank() && !"[]".equals(mcpServersJson.trim())) {
            jdbc.update("""
                    INSERT INTO deployment_revision_mcp_servers(revision_id, mcp_servers, created_at)
                    VALUES (?, CAST(? AS jsonb), ?)
                    """, revisionId, mcpServersJson, at(now));
        }
        jdbc.update("UPDATE deployment SET active_revision_id=?, updated_at=? WHERE id=?",
                revisionId, at(now), deploymentId);
        return new Deployment(deploymentId, name, revisionId, now);
    }

    @Override
    public List<Deployment> listDeployments() {
        return jdbc.query("""
                SELECT id,name,active_revision_id,created_at
                FROM deployment ORDER BY created_at DESC, id DESC
                """, (rs, row) -> new Deployment(rs.getObject("id", UUID.class), rs.getString("name"),
                rs.getObject("active_revision_id", UUID.class), instant(rs, "created_at")));
    }

    @Override
    public Optional<DeploymentRevision> findActiveRevision(UUID deploymentId) {
        return jdbc.query("""
                SELECT r.* FROM deployment d JOIN deployment_revision r ON r.id=d.active_revision_id
                WHERE d.id=?
                """, this::mapRevision, deploymentId).stream().findFirst();
    }

    @Override
    public List<RunEvent> listEvents(UUID runId, long afterCursor) {
        return jdbc.query("""
                SELECT run_id,session_id,cursor,event_type,occurred_at,payload::text payload
                FROM run_event WHERE run_id=? AND cursor>? ORDER BY cursor
                """, (rs, row) -> new RunEvent(rs.getObject("run_id", UUID.class), rs.getString("session_id"),
                rs.getLong("cursor"), rs.getString("event_type"), instant(rs, "occurred_at"),
                rs.getString("payload")), runId, afterCursor);
    }

    @Override
    public CallbackRun lockCallbackRun(UUID runId) {
        List<Run> runs = jdbc.query("SELECT * FROM platform_run WHERE id=? FOR UPDATE", this::mapRun, runId);
        if (runs.isEmpty()) return null;
        Long lastCursor = jdbc.queryForObject("SELECT COALESCE(MAX(cursor),-1) FROM run_event WHERE run_id=?",
                Long.class, runId);
        return new CallbackRun(runs.getFirst(), lastCursor == null ? -1 : lastCursor);
    }

    @Override
    public EventAppendOutcome appendEvent(RunEvent event) {
        List<StoredEvent> existing = jdbc.query("""
                SELECT session_id,event_type,occurred_at,payload::text payload
                FROM run_event WHERE run_id=? AND cursor=?
                """, (rs, row) -> new StoredEvent(rs.getString("session_id"), rs.getString("event_type"),
                instant(rs, "occurred_at"), parse(rs.getString("payload"))), event.runId(), event.cursor());
        JsonNode payload = parse(event.payloadJson());
        Instant occurred = event.occurredAt().truncatedTo(ChronoUnit.MICROS);
        if (!existing.isEmpty()) {
            StoredEvent stored = existing.getFirst();
            return stored.sessionId.equals(event.sessionId()) && stored.type.equals(event.type())
                    && stored.occurredAt.equals(occurred) && stored.payload.equals(payload)
                    ? EventAppendOutcome.REPLAY : EventAppendOutcome.CONFLICT;
        }
        Long maximum = jdbc.queryForObject("SELECT COALESCE(MAX(cursor),-1) FROM run_event WHERE run_id=?",
                Long.class, event.runId());
        if (maximum != null && event.cursor() <= maximum) return EventAppendOutcome.NON_MONOTONIC;
        jdbc.update("""
                INSERT INTO run_event(run_id,session_id,cursor,event_type,payload,occurred_at)
                VALUES (?,?,?,?,CAST(? AS jsonb),?)
                """, event.runId(), event.sessionId(), event.cursor(), event.type(), event.payloadJson(), at(occurred));
        // 提交后再通知 SSE；重放/冲突不得扇出，避免把未写入的 cursor 推给订阅方
        events.publishEvent(new RunEventsCommitted(event.runId()));
        return EventAppendOutcome.INSERTED;
    }

    @Override
    public CompletionOutcome completeRun(UUID runId, String sessionId, String outcome,
                                         String resultJson, Instant completedAt, Instant now) {
        Run run = lockCallbackRun(runId).run();
        RunStatus target = RunStatus.valueOf(outcome.toUpperCase());
        JsonNode proposed = parse(resultJson);
        List<String> storedJson = jdbc.query("SELECT result::text FROM platform_run WHERE id=? AND result IS NOT NULL",
                (rs, row) -> rs.getString(1), runId);
        if (!storedJson.isEmpty()) {
            return run.sessionId().equals(sessionId) && run.status() == target
                    && parse(storedJson.getFirst()).equals(proposed)
                    ? CompletionOutcome.REPLAY : CompletionOutcome.CONFLICT;
        }
        if (!sessionId.equals(run.sessionId()) || (run.status().isTerminal() && run.status() != target)
                || (!run.status().isTerminal() && run.status() != RunStatus.RUNNING
                    && run.status() != RunStatus.DISPATCHING)) {
            return CompletionOutcome.CONFLICT;
        }
        jdbc.update("""
                INSERT INTO run_result(run_id,outcome,summary,output,artifacts,completed_at)
                VALUES (?, ?, NULLIF(CAST(? AS jsonb)->>'summary',''), CAST(? AS jsonb)->'output',
                        CAST(? AS jsonb)->'artifacts', ?)
                """, runId, outcome, resultJson, resultJson, resultJson, at(completedAt));
        jdbc.update("""
                UPDATE platform_run SET status=?, result=CAST(? AS jsonb), state_version=state_version+1,
                  updated_at=?, lease_owner=NULL, lease_expires_at=NULL WHERE id=?
                """, target.name(), resultJson, at(now), runId);
        publishTerminal(runId);
        return CompletionOutcome.COMPLETED;
    }

    @Override
    public boolean bindAccepted(UUID runId, String leaseOwner, long fencingToken,
                                String sessionId, Instant now) {
        return jdbc.update("""
                UPDATE platform_run SET session_id=?, status='RUNNING', state_version=state_version+1,
                  updated_at=? WHERE id=? AND status='DISPATCHING' AND lease_owner=? AND fencing_token=?
                  AND (session_id IS NULL OR session_id=?)
                """, sessionId, at(now), runId, leaseOwner, fencingToken, sessionId) == 1;
    }

    @Override
    public boolean bindCallbackAccepted(UUID runId, UUID runtimeId, String sessionId, Instant now) {
        if (sessionId == null || sessionId.isBlank() || sessionId.length() > 255) return false;
        return jdbc.update("""
                UPDATE platform_run SET session_id=?, status='RUNNING', state_version=state_version+1, updated_at=?
                WHERE id=? AND runtime_id=? AND status='DISPATCHING'
                  AND session_id IS NULL AND execution_id IS NULL AND result IS NULL
                  AND NOT EXISTS (SELECT 1 FROM run_event WHERE run_id=platform_run.id)
                """, sessionId, at(now), runId, runtimeId) == 1;
    }

    @Override
    public boolean rejectFirstDispatch(UUID runId, String leaseOwner, long fencingToken,
                                       long expectedVersion, Instant now) {
        // A later claim may follow a lost 202: absence of local Session is not non-acceptance proof.
        // No runtime result, Session or event is invented for a platform-side rejection.
        boolean rejected = jdbc.update("""
                UPDATE platform_run SET status='FAILED', state_version=state_version+1,
                  updated_at=?, lease_owner=NULL, lease_expires_at=NULL
                WHERE id=? AND status='DISPATCHING' AND lease_owner=? AND fencing_token=?
                  AND fencing_token=1 AND state_version=? AND lease_expires_at>?
                  AND session_id IS NULL AND result IS NULL
                  AND NOT EXISTS (SELECT 1 FROM run_event WHERE run_id=platform_run.id)
                  AND NOT EXISTS (SELECT 1 FROM run_result WHERE run_id=platform_run.id)
                """, at(now), runId, leaseOwner, fencingToken, expectedVersion, at(now)) == 1;
        if (rejected) {
            publishTerminal(runId);
        }
        return rejected;
    }

    @Override
    public boolean cancelBeforeExecution(UUID runId, long expectedVersion, Instant cancelledAt) {
        boolean cancelled = jdbc.update("""
                UPDATE platform_run r SET status='CANCELLED', state_version=state_version+1,
                  updated_at=?, lease_owner=NULL, lease_expires_at=NULL
                WHERE r.id=? AND r.status='DISPATCHING' AND r.state_version=?
                  AND r.session_id IS NULL AND r.result IS NULL
                  AND NOT EXISTS (SELECT 1 FROM run_event e WHERE e.run_id=r.id)
                  AND NOT EXISTS (SELECT 1 FROM run_result x WHERE x.run_id=r.id)
                """, at(cancelledAt), runId, expectedVersion) == 1;
        if (cancelled) {
            publishTerminal(runId);
        }
        return cancelled;
    }

    @Override
    public Optional<RuntimeDispatchSnapshot> load(UUID runId) {
        List<RuntimeDispatchSnapshot> rows = jdbc.query("""
                SELECT r.*, rr.endpoint runtime_endpoint, av.artifact_uri, av.digest,
                       av.manifest::text manifest_json, dr.configuration::text configuration_json,
                       mcp.mcp_servers::text mcp_servers_json,
                       aad.document_canonical agent_document,
                       (reb.deployment_revision_id IS NOT NULL) durable_execution_authority
                FROM platform_run r
                JOIN runtime_registration rr ON rr.id=r.runtime_id
                JOIN agent_version av ON av.id=r.agent_version_id
                JOIN deployment_revision dr ON dr.id=r.deployment_revision_id
                LEFT JOIN deployment_revision_mcp_servers mcp ON mcp.revision_id=r.deployment_revision_id
                LEFT JOIN runtime_execution_binding reb ON reb.deployment_revision_id=r.deployment_revision_id
                -- agent 文档按 agent_version 的 digest 取；它是发布时写入的同一份字节
                LEFT JOIN agent_artifact_document aad ON aad.digest=av.digest
                WHERE r.id=?
                """, (rs, row) -> {
            // sibling mcpServers 从 companion 表加载；不触碰 exact-4 configuration_json
            RuntimeExecutionRequest request = new RuntimeExecutionRequest(
                    rs.getObject("id", UUID.class), rs.getObject("deployment_revision_id", UUID.class),
                    rs.getObject("agent_version_id", UUID.class), rs.getObject("runtime_id", UUID.class),
                    rs.getString("input"), rs.getString("runtime_endpoint"), rs.getString("artifact_uri"),
                    rs.getString("digest"), rs.getString("manifest_json"),
                    rs.getString("configuration_json"), rs.getLong("state_version"),
                    rs.getLong("fencing_token"), rs.getString("session_id"),
                    rs.getBoolean("durable_execution_authority")
                            ? RuntimeBindingAuthority.DURABLE_EXECUTION_PORT
                            : RuntimeBindingAuthority.GATEWAY,
                    rs.getString("mcp_servers_json"),
                    rs.getObject("conversation_id", UUID.class),
                    // 已发布的 agent 文档：runtime 用它注入 prompt，缺失表示该 Run 不绑定 agent
                    rs.getString("agent_document"));
            return new RuntimeDispatchSnapshot(request, RunStatus.valueOf(rs.getString("status")));
        }, runId);
        return rows.stream().findFirst();
    }

    @Override
    public void enqueueDispatch(UUID runId, Instant now) {
        jdbc.update("""
                INSERT INTO outbox_event(id,aggregate_type,aggregate_id,event_type,payload,available_at,created_at)
                VALUES (?,'run',?,'run.dispatch',jsonb_build_object('runId',CAST(? AS text)),?,?)
                ON CONFLICT DO NOTHING
                """, UUID.randomUUID(), runId, runId, at(now), at(now));
    }

    @Override
    @Transactional
    public boolean requestCancellation(UUID runId, Instant requestedAt, String reason) {
        List<RunStatus> locked = jdbc.query("SELECT status FROM platform_run WHERE id=? FOR UPDATE",
                (rs, row) -> RunStatus.valueOf(rs.getString(1)), runId);
        if (locked.isEmpty() || locked.getFirst().isTerminal()) return false;
        if (locked.getFirst() == RunStatus.QUEUED) {
            int queued = jdbc.update("""
                UPDATE platform_run SET status='CANCELLED', state_version=state_version+1,
                  updated_at=?, lease_owner=NULL, lease_expires_at=NULL
                WHERE id=? AND status='QUEUED'
                """, at(requestedAt), runId);
            if (queued != 1) return false;
            jdbc.update("""
                    UPDATE outbox_event SET status='PUBLISHED', published_at=?, lease_owner=NULL, lease_expires_at=NULL
                    WHERE aggregate_id=? AND event_type='run.dispatch' AND status<>'PUBLISHED'
                    """, at(requestedAt), runId);
            publishTerminal(runId);
            return true;
        }
        if (locked.getFirst() != RunStatus.DISPATCHING && locked.getFirst() != RunStatus.RUNNING) return false;
        String payload;
        try {
            payload = json.writeValueAsString(json.createObjectNode()
                    .put("runId", runId.toString())
                    .put("requestedAt", requestedAt.toString())
                    .put("reason", reason));
        } catch (JsonProcessingException failure) {
            throw new IllegalArgumentException("invalid cancellation", failure);
        }
        return jdbc.update("""
                INSERT INTO outbox_event(id,aggregate_type,aggregate_id,event_type,payload,available_at,created_at)
                SELECT ?,'run',?,'run.cancel',CAST(? AS jsonb),?,?
                WHERE EXISTS (SELECT 1 FROM platform_run WHERE id=? AND status IN ('DISPATCHING','RUNNING'))
                ON CONFLICT DO NOTHING
                """, UUID.randomUUID(), runId, payload, at(requestedAt), at(requestedAt), runId) == 1;
    }

    private AgentDefinition mapAgent(ResultSet rs, int row) throws SQLException {
        return new AgentDefinition(rs.getObject("id", UUID.class), rs.getString("name"),
                rs.getString("description"), rs.getString("owner_id"), instant(rs, "created_at"));
    }

    private RuntimeResource mapRuntime(ResultSet rs, int row) throws SQLException {
        JsonNode capabilities = parse(rs.getString("capabilities"));
        List<String> values = new ArrayList<>();
        capabilities.forEach(value -> values.add(value.asText()));
        JsonNode studio = parse(rs.getString("studio_metadata"));
        String baseUrl = studio.path("baseUrl").asText(null);
        return new RuntimeResource(rs.getObject("id", UUID.class), rs.getString("name"),
                rs.getString("adapter_version"), URI.create(rs.getString("endpoint")), values,
                new StudioMetadata(studio.path("enabled").asBoolean(), baseUrl == null ? null : URI.create(baseUrl),
                        studio.path("sessionDeepLink").asText("none"), studio.path("navigationVersion").asText(null)),
                rs.getString("health"), nullableInstant(rs, "last_heartbeat_at"), instant(rs, "created_at"));
    }

    private DeploymentRevision mapRevision(ResultSet rs, int row) throws SQLException {
        return new DeploymentRevision(rs.getObject("id", UUID.class), rs.getObject("deployment_id", UUID.class),
                rs.getInt("revision"), rs.getObject("agent_version_id", UUID.class),
                rs.getObject("runtime_id", UUID.class), rs.getString("configuration"), instant(rs, "created_at"));
    }

    private Run mapRun(ResultSet rs, int row) throws SQLException {
        return new Run(rs.getObject("id", UUID.class), rs.getObject("deployment_revision_id", UUID.class),
                rs.getObject("agent_version_id", UUID.class), rs.getObject("runtime_id", UUID.class),
                rs.getString("input"), RunStatus.valueOf(rs.getString("status")), rs.getString("session_id"),
                rs.getLong("state_version"), instant(rs, "created_at"), instant(rs, "updated_at"));
    }

    private JsonNode parse(String value) {
        try { return json.readTree(value); }
        catch (JsonProcessingException failure) { throw new IllegalArgumentException("invalid JSON", failure); }
    }

    /**
     * 终态行已写下后通知等待方；监听器在 AFTER_COMMIT 再读，避免读到未提交快照
     *
     * @param runId 刚变成终态的 Run
     */
    private void publishTerminal(UUID runId) {
        events.publishEvent(new RunBecameTerminal(runId));
    }

    private static OffsetDateTime at(Instant instant) { return instant.atOffset(ZoneOffset.UTC); }
    private static Instant instant(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, OffsetDateTime.class).toInstant().truncatedTo(ChronoUnit.MICROS);
    }
    private static Instant nullableInstant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
    private record StoredEvent(String sessionId, String type, Instant occurredAt, JsonNode payload) {}
}
