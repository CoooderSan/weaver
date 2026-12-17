package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import io.ecochain.weaver.platform.application.invocation.Invoker;
import io.ecochain.weaver.platform.application.invocation.InvokerRepository;
import io.ecochain.weaver.platform.application.invocation.InvokerSummary;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Array;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * invoker / credential hash / deployment 绑定的 JDBC 存储。从不读写明文密钥。
 */
@Repository
public class JdbcInvokerRepository implements InvokerRepository {
    private static final String CURRENT_SECRET_LAST4 = """
            (SELECT c.secret_last4 FROM invoker_credential c
             WHERE c.invoker_id = i.id AND c.revoked_at IS NULL
             ORDER BY c.created_at DESC, c.id DESC LIMIT 1) AS current_secret_last4
            """;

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
     * 插入凭证哈希和显示用末四位。同一哈希冲突视为编程错误。
     *
     * @param id        凭证行 ID
     * @param invokerId 调用方 ID
     * @param secretHash SHA-256 小写十六进制
     * @param secretLast4 显示用末四位
     * @param createdAt 创建时间
     */
    public void insertCredential(UUID id, UUID invokerId, String secretHash, String secretLast4, Instant createdAt) {
        try {
            jdbc.update("""
                    INSERT INTO invoker_credential(id, invoker_id, secret_hash, secret_last4, created_at)
                    VALUES (?, ?, ?, ?, ?)
                    """, id, invokerId, secretHash, secretLast4, timestamp(createdAt));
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
     * 锁住调用方行，使轮换与首次签发串行。
     *
     * @param id 调用方 ID
     */
    @Override
    public void lock(UUID id) {
        jdbc.query("SELECT id FROM invoker WHERE id=? FOR UPDATE", rs -> {
        }, id);
    }

    @Override
    public boolean hasActiveCredential(UUID invokerId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM invoker_credential WHERE invoker_id=? AND revoked_at IS NULL)
                """, Boolean.class, invokerId));
    }

    /**
     * 修改公开别名。不触碰凭证或绑定。
     *
     * @param id      调用方 ID
     * @param subject 新别名
     * @return 是否更新到一行
     */
    @Override
    public boolean updateSubject(UUID id, String subject) {
        return jdbc.update("""
                UPDATE invoker SET subject=? WHERE id=? AND deleted_at IS NULL
                """, subject, id) == 1;
    }

    @Override
    public boolean disable(UUID id, Instant disabledAt) {
        return jdbc.update("""
                UPDATE invoker SET disabled_at=?
                WHERE id=? AND deleted_at IS NULL AND disabled_at IS NULL
                """, timestamp(disabledAt), id) == 1;
    }

    @Override
    public boolean enable(UUID id) {
        return jdbc.update("""
                UPDATE invoker SET disabled_at=NULL
                WHERE id=? AND deleted_at IS NULL AND disabled_at IS NOT NULL
                """, id) == 1;
    }

    @Override
    public boolean markDeleted(UUID id, Instant deletedAt) {
        return jdbc.update("""
                UPDATE invoker SET deleted_at=?
                WHERE id=? AND deleted_at IS NULL
                """, timestamp(deletedAt), id) == 1;
    }

    @Override
    public int deleteBindings(UUID invokerId) {
        return jdbc.update("DELETE FROM invoker_deployment_binding WHERE invoker_id=?", invokerId);
    }

    /**
     * 把仍有效的凭证哈希标成作废。不改哈希，不删行，不写明文。
     *
     * @param invokerId 调用方
     * @param revokedAt 作废时间
     * @return 作废行数
     */
    @Override
    public int revokeActiveCredentials(UUID invokerId, Instant revokedAt) {
        return jdbc.update("""
                UPDATE invoker_credential SET revoked_at=?
                WHERE invoker_id=? AND revoked_at IS NULL
                """, timestamp(revokedAt), invokerId);
    }

    /**
     * 删除一条开通。不存在则 false。
     *
     * @param invokerId    调用方
     * @param deploymentId Deployment
     * @return 是否删掉一行
     */
    @Override
    public boolean deleteBinding(UUID invokerId, UUID deploymentId) {
        return jdbc.update("""
                DELETE FROM invoker_deployment_binding
                WHERE invoker_id=? AND deployment_id=?
                """, invokerId, deploymentId) == 1;
    }

    /**
     * 按创建时间新到旧列出调用方。一次查出绑定，不含密钥。
     *
     * @return 列表；可空
     */
    @Override
    public List<InvokerSummary> list() {
        return jdbc.query("""
                SELECT i.id, i.subject, i.created_at, (i.disabled_at IS NOT NULL) AS disabled,
                       %s,
                       COALESCE(array_agg(b.deployment_id ORDER BY b.created_at, b.deployment_id)
                           FILTER (WHERE b.deployment_id IS NOT NULL), ARRAY[]::uuid[]) AS deployment_ids
                FROM invoker i
                LEFT JOIN invoker_deployment_binding b ON b.invoker_id = i.id
                WHERE i.deleted_at IS NULL
                GROUP BY i.id, i.subject, i.created_at, i.disabled_at
                ORDER BY i.created_at DESC, i.id DESC
                """.formatted(CURRENT_SECRET_LAST4), (rs, row) -> {
                    List<UUID> deploymentIds = uuids(rs.getArray("deployment_ids"));
                    return new InvokerSummary(rs.getObject("id", UUID.class), rs.getString("subject"),
                            rs.getTimestamp("created_at").toInstant(), deploymentIds.size(), deploymentIds,
                            rs.getString("current_secret_last4"), rs.getBoolean("disabled"));
                });
    }

    /**
     * @param id 调用方 ID
     * @return 调用方；缺失 empty
     */
    @Override
    public Optional<Invoker> find(UUID id) {
        return load(id, false);
    }

    @Override
    public Optional<Invoker> findIncludingDeleted(UUID id) {
        return load(id, true);
    }

    private Optional<Invoker> load(UUID id, boolean includeDeleted) {
        String visibility = includeDeleted ? "" : " AND i.deleted_at IS NULL";
        List<Invoker> rows = jdbc.query("""
                SELECT i.id, i.subject, i.created_at,
                       (i.disabled_at IS NOT NULL) AS disabled,
                       (i.deleted_at IS NOT NULL) AS deleted,
                       %s
                FROM invoker i WHERE i.id=?%s
                """.formatted(CURRENT_SECRET_LAST4, visibility), (rs, row) -> new Invoker(
                rs.getObject("id", UUID.class),
                rs.getString("subject"),
                rs.getTimestamp("created_at").toInstant(),
                List.of(),
                rs.getString("current_secret_last4"),
                rs.getBoolean("disabled"),
                rs.getBoolean("deleted")), id);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        Invoker base = rows.getFirst();
        List<UUID> deployments = jdbc.query("""
                SELECT deployment_id FROM invoker_deployment_binding
                WHERE invoker_id=? ORDER BY created_at, deployment_id
                """, (rs, row) -> rs.getObject(1, UUID.class), id);
        return Optional.of(new Invoker(base.id(), base.subject(), base.createdAt(), deployments,
                base.currentSecretLast4(), base.disabled(), base.deleted()));
    }

    /**
     * 用仍有效的哈希查找调用方。已作废的哈希不认证。
     *
     * @param secretHash SHA-256 小写十六进制
     * @return 调用方；未知或已作废时 empty
     */
    public Optional<Invoker> findBySecretHash(String secretHash) {
        return findCredentialOwner(secretHash, true);
    }

    /**
     * 用哈希查找调用方，包含已作废的凭证。不能用于认证。
     *
     * @param secretHash SHA-256 小写十六进制
     * @return 调用方；从未签发过该哈希时 empty
     */
    @Override
    public Optional<Invoker> findBySecretHashAny(String secretHash) {
        return findCredentialOwner(secretHash, false);
    }

    private Optional<Invoker> findCredentialOwner(String secretHash, boolean activeOnly) {
        String revoked = activeOnly ? " AND revoked_at IS NULL" : "";
        List<UUID> ids = jdbc.query("""
                SELECT invoker_id FROM invoker_credential
                WHERE secret_hash=?
                """ + revoked, (rs, row) -> rs.getObject(1, UUID.class), secretHash);
        if (ids.isEmpty()) {
            return Optional.empty();
        }
        return activeOnly ? find(ids.getFirst()) : findIncludingDeleted(ids.getFirst());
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

    private static List<UUID> uuids(Array array) throws SQLException {
        if (array == null) {
            return List.of();
        }
        Object raw = array.getArray();
        if (raw instanceof UUID[] typed) {
            return List.of(typed);
        }
        if (!(raw instanceof Object[] objects)) {
            return List.of();
        }
        List<UUID> ids = new ArrayList<>();
        for (Object object : objects) {
            if (object instanceof UUID uuid) {
                ids.add(uuid);
            } else if (object != null) {
                ids.add(UUID.fromString(object.toString()));
            }
        }
        return List.copyOf(ids);
    }
}
