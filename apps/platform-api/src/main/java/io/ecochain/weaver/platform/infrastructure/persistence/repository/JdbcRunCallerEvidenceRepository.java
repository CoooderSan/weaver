package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import io.ecochain.weaver.platform.domain.repository.RunCallerEvidenceRepository;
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
 * run_caller_evidence 表的 JDBC 实现；冲突视为编程错误（创建路径应只写一次）
 */
@Repository
public class JdbcRunCallerEvidenceRepository implements RunCallerEvidenceRepository {
    private final JdbcTemplate jdbc;

    /**
     * @param jdbc Spring JDBC；不可空
     */
    public JdbcRunCallerEvidenceRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 写入调用方证据；同一 Run 仅允许一次
     *
     * @param runId        Run ID；不可空
     * @param evidenceJson 非密 JSON 对象文本；不可空
     * @param createdAt    写入时间
     */
    @Override
    public void insert(UUID runId, String evidenceJson, Instant createdAt) {
        try {
            int rows = jdbc.update("""
                    INSERT INTO run_caller_evidence(run_id, evidence, created_at)
                    VALUES (?, CAST(? AS jsonb), ?)
                    """, runId, evidenceJson, Timestamp.from(createdAt.atZone(ZoneOffset.UTC).toInstant()));
            if (rows != 1) {
                throw new IllegalStateException("failed to persist run caller evidence");
            }
        } catch (DuplicateKeyException failure) {
            throw new IllegalStateException("run caller evidence already exists", failure);
        }
    }

    /**
     * 读取调用方证据
     *
     * @param runId Run ID
     * @return 证据 JSON；缺失时 empty
     */
    @Override
    public Optional<String> find(UUID runId) {
        List<String> rows = jdbc.query("""
                SELECT evidence::text FROM run_caller_evidence WHERE run_id=?
                """, (rs, row) -> rs.getString(1), runId);
        return rows.stream().findFirst();
    }
}
