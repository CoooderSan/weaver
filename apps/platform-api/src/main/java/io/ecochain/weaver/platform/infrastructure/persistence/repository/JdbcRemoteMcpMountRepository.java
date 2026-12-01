package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import io.ecochain.weaver.platform.domain.repository.RemoteMcpMountRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * JDBC 实现 remote MCP companion 表读写
 */
@Repository
public class JdbcRemoteMcpMountRepository implements RemoteMcpMountRepository {
    private final JdbcTemplate jdbc;

    /**
     * @param jdbc Spring JDBC；不可为 null
     */
    public JdbcRemoteMcpMountRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void insertRevisionMcpServers(UUID revisionId, String mcpServersJson, Instant now) {
        int rows = jdbc.update("""
                INSERT INTO deployment_revision_mcp_servers(revision_id, mcp_servers, created_at)
                VALUES (?, CAST(? AS jsonb), ?)
                """, revisionId, mcpServersJson, Timestamp.from(now.atZone(ZoneOffset.UTC).toInstant()));
        if (rows != 1) {
            throw new IllegalStateException("failed to persist revision mcpServers");
        }
    }

    @Override
    public Optional<String> findRevisionMcpServers(UUID revisionId) {
        List<String> rows = jdbc.query("""
                SELECT mcp_servers::text FROM deployment_revision_mcp_servers WHERE revision_id=?
                """, (rs, i) -> rs.getString(1), revisionId);
        return rows.stream().findFirst();
    }

    @Override
    public Optional<String> findSlots(UUID agentVersionId) {
        List<String> rows = jdbc.query("""
                SELECT slots::text FROM agent_version_remote_mcp_slots WHERE agent_version_id=?
                """, (rs, i) -> rs.getString(1), agentVersionId);
        return rows.stream().findFirst();
    }

    @Override
    public void replaceSlots(UUID agentVersionId, String slotsJson, Instant now) {
        Timestamp at = Timestamp.from(now.atZone(ZoneOffset.UTC).toInstant());
        int updated = jdbc.update("""
                UPDATE agent_version_remote_mcp_slots
                SET slots=CAST(? AS jsonb), updated_at=?
                WHERE agent_version_id=?
                """, slotsJson, at, agentVersionId);
        if (updated == 0) {
            jdbc.update("""
                    INSERT INTO agent_version_remote_mcp_slots(agent_version_id, slots, created_at, updated_at)
                    VALUES (?, CAST(? AS jsonb), ?, ?)
                    """, agentVersionId, slotsJson, at, at);
        }
    }
}
