package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import io.ecochain.weaver.platform.application.invocation.Invoker;
import io.ecochain.weaver.platform.application.invocation.InvokerRepository;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * invoker / credential hash / deployment 绑定的 JDBC 存储。从不读写明文密钥。
 */
@Repository
public class JdbcInvokerRepository implements InvokerRepository {
    private final JdbcTemplate jdbc;

    /**
     * @param jdbc Spring JDBC；不可空
     */
    public JdbcInvokerRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 插入调用方身份行。
     *
     * @param id        调用方 ID
     * @param subject   公开主体
     * @param createdAt 创建时间
     */
    public void insertInvoker(UUID id, String subject, Instant createdAt) {
        jdbc.update("""
                INSERT INTO invoker(id, subject, created_at)
                VALUES (?, ?, ?)
                """, id, subject, timestamp(createdAt));
    }

    /**
     * 插入凭证哈希。同一哈希冲突视为编程错误。
     *
     * @param id        凭证行 ID
     * @param invokerId 调用方 ID
     * @param secretHash SHA-256 小写十六进制
     * @param createdAt 创建时间
     */
    public void insertCredential(UUID id, UUID invokerId, String secretHash, Instant createdAt) {
        try {
            jdbc.update("""
                    INSERT INTO invoker_credential(id, invoker_id, secret_hash, created_at)
                    VALUES (?, ?, ?, ?)
                    """, id, invokerId, secretHash, timestamp(createdAt));
        } catch (DuplicateKeyException failure) {
            throw new IllegalStateException("invoker credential hash already exists", failure);
        }
    }

    /**
     * 绑定 Deployment。相同主键重放返回 false。
     *
     * @param invokerId    调用方
     * @param deploymentId Deployment
     * @param createdAt    绑定时间
     * @return 是否新插入
     */
    public boolean insertBinding(UUID invokerId, UUID deploymentId, Instant createdAt) {
        int rows = jdbc.update("""
                INSERT INTO invoker_deployment_binding(invoker_id, deployment_id, created_at)
                VALUES (?, ?, ?)
                ON CONFLICT (invoker_id, deployment_id) DO NOTHING
                """, invokerId, deploymentId, timestamp(createdAt));
        return rows == 1;
    }

    /**
     * @param id 调用方 ID
     * @return 调用方；缺失 empty
     */
    public Optional<Invoker> find(UUID id) {
        List<Invoker> rows = jdbc.query("""
                SELECT id, subject, created_at FROM invoker WHERE id=?
                """, (rs, row) -> new Invoker(
                rs.getObject("id", UUID.class),
                rs.getString("subject"),
                rs.getTimestamp("created_at").toInstant(),
                List.of()), id);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        Invoker base = rows.getFirst();
        List<UUID> deployments = jdbc.query("""
                SELECT deployment_id FROM invoker_deployment_binding
                WHERE invoker_id=? ORDER BY created_at, deployment_id
                """, (rs, row) -> rs.getObject(1, UUID.class), id);
        return Optional.of(new Invoker(base.id(), base.subject(), base.createdAt(), deployments));
    }

    /**
     * 用哈希查找调用方。
     *
     * @param secretHash SHA-256 小写十六进制
     * @return 调用方；未知 empty
     */
    public Optional<Invoker> findBySecretHash(String secretHash) {
        List<UUID> ids = jdbc.query("""
                SELECT invoker_id FROM invoker_credential WHERE secret_hash=?
                """, (rs, row) -> rs.getObject(1, UUID.class), secretHash);
        if (ids.isEmpty()) {
            return Optional.empty();
        }
        return find(ids.getFirst());
    }

    /**
     * @param invokerId    调用方
     * @param deploymentId Deployment
     * @return 是否已绑定
     */
    public boolean isBound(UUID invokerId, UUID deploymentId) {
        Integer count = jdbc.queryForObject("""
                SELECT count(*) FROM invoker_deployment_binding
                WHERE invoker_id=? AND deployment_id=?
                """, Integer.class, invokerId, deploymentId);
        return count != null && count > 0;
    }

    private static Timestamp timestamp(Instant instant) {
        return Timestamp.from(instant.atZone(ZoneOffset.UTC).toInstant());
    }
}
