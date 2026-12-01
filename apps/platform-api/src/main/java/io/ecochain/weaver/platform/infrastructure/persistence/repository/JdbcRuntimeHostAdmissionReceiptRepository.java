package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import io.ecochain.weaver.platform.domain.repository.RuntimeHostAdmissionReceiptRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * 准入回执平台投影 JDBC 适配；冲突时以既有回执为准，保证跨副本读一致
 */
@Repository
public class JdbcRuntimeHostAdmissionReceiptRepository implements RuntimeHostAdmissionReceiptRepository {
    private final JdbcTemplate jdbc;

    /**
     * @param jdbc Spring JDBC；不可空
     */
    public JdbcRuntimeHostAdmissionReceiptRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<String> find(UUID runtimeId, UUID deploymentRevisionId) {
        Objects.requireNonNull(runtimeId, "runtimeId");
        Objects.requireNonNull(deploymentRevisionId, "deploymentRevisionId");
        return jdbc.query("""
                        SELECT receipt_canonical FROM runtime_host_admission_receipt
                        WHERE runtime_id=? AND deployment_revision_id=?
                        """,
                (rs, row) -> rs.getString(1), runtimeId, deploymentRevisionId).stream().findFirst();
    }

    @Override
    public String upsertCanonical(UUID runtimeId, UUID deploymentRevisionId, String receiptCanonical,
                                  Instant admittedAt, Instant now) {
        Objects.requireNonNull(runtimeId, "runtimeId");
        Objects.requireNonNull(deploymentRevisionId, "deploymentRevisionId");
        Objects.requireNonNull(receiptCanonical, "receiptCanonical");
        Objects.requireNonNull(admittedAt, "admittedAt");
        Objects.requireNonNull(now, "now");
        // ON CONFLICT DO NOTHING：首写权威，副本重放/重 admit 不得改写已钉死的回执
        jdbc.update("""
                INSERT INTO runtime_host_admission_receipt(
                    runtime_id, deployment_revision_id, receipt_canonical, admitted_at, updated_at)
                VALUES (?,?,?,?,?)
                ON CONFLICT (runtime_id, deployment_revision_id) DO NOTHING
                """, runtimeId, deploymentRevisionId, receiptCanonical, at(admittedAt), at(now));
        return find(runtimeId, deploymentRevisionId)
                .orElseThrow(() -> new IllegalStateException("admission receipt upsert missing"));
    }

    private static OffsetDateTime at(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
