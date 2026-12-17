package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import io.ecochain.weaver.platform.application.invocation.InvokerRunOutcome;
import io.ecochain.weaver.platform.domain.model.InvokerRunHistory;
import io.ecochain.weaver.platform.domain.model.RunQuery;
import io.ecochain.weaver.platform.domain.model.RunSummary;
import io.ecochain.weaver.platform.domain.repository.PlatformReadRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

@Repository
public class JdbcPlatformReadRepository implements PlatformReadRepository {
    private static final String RUN_SELECT = """
            SELECT r.id,r.agent_version_id,r.deployment_revision_id,r.runtime_id,r.status,r.created_at,r.updated_at,
                   a.id agent_id,a.name agent_name,av.version,d.id deployment_id,d.name deployment_name,
                   dr.revision,rr.name runtime_name,
                   NULLIF(e.evidence->>'invokerId', '') IS NOT NULL AS key_initiated,
                   e.evidence #>> '{authorization,decision}' AS authorization_decision
            FROM platform_run r
            JOIN deployment_revision dr ON dr.id=r.deployment_revision_id
            JOIN deployment d ON d.id=dr.deployment_id
            JOIN agent_version av ON av.id=r.agent_version_id
            JOIN agent_definition a ON a.id=av.agent_id
            JOIN runtime_registration rr ON rr.id=r.runtime_id
            LEFT JOIN run_caller_evidence e ON e.run_id=r.id
            """;
    private final JdbcTemplate jdbc;

    public JdbcPlatformReadRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Override
    public List<RunSummary> listRuns(RunQuery query) {
        StringBuilder sql = new StringBuilder(RUN_SELECT).append(" WHERE 1=1");
        List<Object> args = new ArrayList<>();
        add(sql, args, "r.id=?", query.runId());
        add(sql, args, "r.status=?", query.status() == null ? null : query.status().toUpperCase(Locale.ROOT));
        add(sql, args, "a.id=?", query.agentId());
        add(sql, args, "d.id=?", query.deploymentId());
        add(sql, args, "r.runtime_id=?", query.runtimeId());
        add(sql, args, "r.created_at>=?", at(query.createdAfter()));
        add(sql, args, "r.created_at<?", at(query.createdBefore()));
        if (query.position() != null) {
            sql.append(" AND (r.created_at,r.id)<(?,?)");
            args.add(at(query.position().createdAt()));
            args.add(query.position().id());
        }
        sql.append(" ORDER BY r.created_at DESC,r.id DESC LIMIT ?");
        args.add(query.limit() + 1);
        return jdbc.query(sql.toString(), this::summary, args.toArray());
    }

    /**
     * 只投影时间、Deployment 和三态所需字段。不读取证据里的其他键。
     *
     * @param invokerId 调用方
     * @return 该 Key 发起的 Run，新到旧
     */
    @Override
    public List<InvokerRunHistory> listInvokerRuns(UUID invokerId) {
        return jdbc.query("""
                SELECT r.id, r.created_at, lower(r.status) AS run_status,
                       d.id AS deployment_id, d.name AS deployment_name,
                       e.evidence #>> '{authorization,decision}' AS authorization_decision
                FROM run_caller_evidence e
                JOIN platform_run r ON r.id = e.run_id
                JOIN deployment_revision dr ON dr.id = r.deployment_revision_id
                JOIN deployment d ON d.id = dr.deployment_id
                WHERE e.evidence->>'invokerId' = ?
                ORDER BY r.created_at DESC, r.id DESC
                """, (rs, row) -> {
                    String status = rs.getString("run_status");
                    String decision = rs.getString("authorization_decision");
                    return new InvokerRunHistory(uuid(rs, "id"), instant(rs, "created_at"),
                            uuid(rs, "deployment_id"), rs.getString("deployment_name"), status,
                            InvokerRunOutcome.of(decision, status));
                }, invokerId.toString());
    }

    @Override
    public Optional<RunSummary> findLineage(UUID id) {
        return jdbc.query(RUN_SELECT + " WHERE r.id=?", this::summary, id).stream().findFirst();
    }

    @Override
    public Optional<DeploymentRow> findDeployment(UUID id) {
        return jdbc.query("""
                SELECT d.id,d.name,d.active_revision_id,d.created_at,
                       a.id agent_id,a.name agent_name,av.id agent_version_id,av.version,
                       rr.id runtime_id,rr.name runtime_name,dr.revision,dr.configuration::text configuration,
                       CASE
                         WHEN EXISTS (SELECT 1 FROM deployment_admission_bundle ab WHERE ab.revision_id=dr.id)
                           THEN 'host-receipt'
                         ELSE 'legacy'
                       END admission_source
                FROM deployment d
                JOIN deployment_revision dr ON dr.id=d.active_revision_id
                JOIN agent_version av ON av.id=dr.agent_version_id
                JOIN agent_definition a ON a.id=av.agent_id
                JOIN runtime_registration rr ON rr.id=dr.runtime_id WHERE d.id=?
                """, (rs, row) -> new DeploymentRow(uuid(rs,"id"),rs.getString("name"),
                uuid(rs,"active_revision_id"),instant(rs,"created_at"),uuid(rs,"agent_id"),
                rs.getString("agent_name"),uuid(rs,"agent_version_id"),rs.getString("version"),
                uuid(rs,"runtime_id"),rs.getString("runtime_name"),rs.getInt("revision"),
                rs.getString("configuration"),rs.getString("admission_source")), id).stream().findFirst();
    }

    private RunSummary summary(ResultSet rs, int row) throws SQLException {
        String status = rs.getString("status").toLowerCase(Locale.ROOT);
        String outcome = rs.getBoolean("key_initiated")
                ? InvokerRunOutcome.of(rs.getString("authorization_decision"), status)
                : null;
        return new RunSummary(uuid(rs,"id"),uuid(rs,"agent_id"),rs.getString("agent_name"),
                uuid(rs,"agent_version_id"),rs.getString("version"),uuid(rs,"deployment_id"),
                rs.getString("deployment_name"),uuid(rs,"deployment_revision_id"),rs.getInt("revision"),
                uuid(rs,"runtime_id"),rs.getString("runtime_name"),status,outcome,
                instant(rs,"created_at"),instant(rs,"updated_at"));
    }

    private static void add(StringBuilder sql, List<Object> args, String predicate, Object value) {
        if (value != null) { sql.append(" AND ").append(predicate); args.add(value); }
    }
    private static UUID uuid(ResultSet rs, String name) throws SQLException { return rs.getObject(name, UUID.class); }
    private static Instant instant(ResultSet rs, String name) throws SQLException {
        return rs.getObject(name, OffsetDateTime.class).toInstant();
    }
    private static OffsetDateTime at(Instant value) { return value == null ? null : value.atOffset(ZoneOffset.UTC); }
}
