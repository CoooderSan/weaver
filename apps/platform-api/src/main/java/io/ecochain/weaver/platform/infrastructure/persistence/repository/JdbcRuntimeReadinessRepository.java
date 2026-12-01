package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import io.ecochain.weaver.platform.domain.model.RuntimeReadiness.Challenge;
import io.ecochain.weaver.platform.domain.model.RuntimeReadiness.Outcome;
import io.ecochain.weaver.platform.domain.model.RuntimeReadiness.Phase;
import io.ecochain.weaver.platform.domain.model.RuntimeReadiness.Receipt;
import io.ecochain.weaver.platform.domain.model.RuntimeReadinessDigests;
import io.ecochain.weaver.platform.domain.repository.RuntimeReadinessRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Repository
public class JdbcRuntimeReadinessRepository implements RuntimeReadinessRepository {
    private static final String PENDING_REASON = "verification-pending";
    private final JdbcTemplate jdbc;

    public JdbcRuntimeReadinessRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional
    public Reservation reserve(Challenge challenge) {
        int inserted = jdbc.update("""
                INSERT INTO runtime_readiness_receipt(challenge_id,runtime_id,job_id,phase,runtime_instance_id,
                  runtime_release_digest,composition_set_digest,binding_set_digest,incarnation_id,config_digest,
                  fencing_token,challenge_digest,receipt_schema_version,outcome,reason_code,evidence_digest,receipt_digest,challenged_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,'UNKNOWN',?,?,?,?)
                ON CONFLICT(runtime_id,job_id,phase,runtime_release_digest,composition_set_digest,binding_set_digest,
                  runtime_instance_id,incarnation_id,config_digest,fencing_token) DO NOTHING
                """, challenge.id(), challenge.runtimeId(), challenge.jobId(), challenge.phase().name(), challenge.runtimeInstanceId(),
                challenge.runtimeReleaseDigest(), challenge.compositionSetDigest(), challenge.bindingSetDigest(),
                challenge.incarnationId(), challenge.configDigest(), challenge.fencingToken(),
                challenge.challengeDigest(), RuntimeReadinessDigests.RECEIPT_SCHEMA, PENDING_REASON, challenge.challengeDigest(),
                RuntimeReadinessDigests.receipt(challenge.challengeDigest(), Outcome.UNKNOWN, PENDING_REASON, challenge.challengeDigest()),
                Timestamp.from(challenge.challengedAt()));
        Receipt receipt = inserted == 1 ? require(challenge.id()) : requireIdentity(challenge);
        return new Reservation(inserted == 1, receipt);
    }

    @Override
    @Transactional
    public Receipt decide(UUID challengeId, String challengeDigest, Outcome outcome, String reasonCode,
                          String evidenceDigest, Instant decidedAt) {
        if (challengeId == null || challengeDigest == null || decidedAt == null
                || (outcome != Outcome.READY && outcome != Outcome.REJECTED)) {
            throw new IllegalArgumentException("invalid-runtime-readiness-decision");
        }
        String pendingDigest = RuntimeReadinessDigests.receipt(challengeDigest, Outcome.UNKNOWN,
                PENDING_REASON, challengeDigest);
        String proposedDigest = RuntimeReadinessDigests.receipt(challengeDigest, outcome, reasonCode, evidenceDigest);
        int changed = jdbc.update("""
                UPDATE runtime_readiness_receipt SET outcome=?,reason_code=?,evidence_digest=?,receipt_digest=?,decided_at=?
                WHERE challenge_id=? AND challenge_digest=? AND outcome='UNKNOWN' AND decided_at IS NULL
                  AND reason_code=? AND evidence_digest=? AND receipt_digest=?
                """, outcome.name(), reasonCode, evidenceDigest, proposedDigest,
                Timestamp.from(decidedAt), challengeId, challengeDigest,
                PENDING_REASON, challengeDigest, pendingDigest);
        Receipt stored = require(challengeId);
        if ((changed != 1 && !sameDecision(stored, outcome, reasonCode, evidenceDigest, proposedDigest))
                || !stored.challenge().challengeDigest().equals(challengeDigest)) {
            throw new IllegalStateException("runtime-readiness-decision-conflict");
        }
        return stored;
    }

    @Override
    public Receipt decideUnknown(UUID challengeId, String challengeDigest, String reasonCode,
                                 String evidenceDigest, Instant decidedAt) {
        String pendingDigest = RuntimeReadinessDigests.receipt(challengeDigest, Outcome.UNKNOWN,
                PENDING_REASON, challengeDigest);
        String proposedDigest = RuntimeReadinessDigests.receipt(challengeDigest, Outcome.UNKNOWN,
                reasonCode, evidenceDigest);
        int changed = jdbc.update("""
                UPDATE runtime_readiness_receipt SET reason_code=?,evidence_digest=?,receipt_digest=?
                WHERE challenge_id=? AND challenge_digest=? AND outcome='UNKNOWN' AND decided_at IS NULL
                  AND reason_code=? AND evidence_digest=? AND receipt_digest=?
                """, reasonCode, evidenceDigest, proposedDigest, challengeId, challengeDigest,
                PENDING_REASON, challengeDigest, pendingDigest);
        Receipt stored = require(challengeId);
        if ((changed != 1 && !sameDecision(stored, Outcome.UNKNOWN, reasonCode, evidenceDigest, proposedDigest))
                || !stored.challenge().challengeDigest().equals(challengeDigest)) {
            throw new IllegalStateException("runtime-readiness-decision-conflict");
        }
        return stored;
    }

    private boolean sameDecision(Receipt stored, Outcome outcome, String reasonCode,
                                 String evidenceDigest, String receiptDigest) {
        return stored.outcome() == outcome
                && stored.reasonCode().equals(reasonCode)
                && stored.evidenceDigest().equals(evidenceDigest)
                && stored.receiptDigest().equals(receiptDigest);
    }

    @Override
    public Optional<Receipt> find(UUID challengeId) {
        return jdbc.query("SELECT * FROM runtime_readiness_receipt WHERE challenge_id=?", this::map, challengeId)
                .stream().findFirst();
    }

    private Receipt require(UUID challengeId) {
        return find(challengeId).orElseThrow(() -> new IllegalStateException("runtime-readiness-receipt-missing"));
    }

    private Receipt requireIdentity(Challenge challenge) {
        var receipts = jdbc.query("""
                SELECT * FROM runtime_readiness_receipt
                WHERE runtime_id=? AND job_id=? AND phase=? AND runtime_release_digest=?
                  AND runtime_instance_id=? AND composition_set_digest=? AND binding_set_digest=? AND incarnation_id=? AND config_digest=?
                  AND fencing_token=?
                """, this::map, challenge.runtimeId(), challenge.jobId(), challenge.phase().name(),
                challenge.runtimeReleaseDigest(), challenge.runtimeInstanceId(), challenge.compositionSetDigest(), challenge.bindingSetDigest(),
                challenge.incarnationId(), challenge.configDigest(), challenge.fencingToken());
        if (receipts.size() != 1) throw new IllegalStateException("runtime-readiness-identity-conflict");
        return receipts.getFirst();
    }

    private Receipt map(ResultSet rs, int ignored) throws SQLException {
        Timestamp decided = rs.getTimestamp("decided_at");
        Challenge challenge = new Challenge(rs.getObject("challenge_id", UUID.class),
                rs.getObject("runtime_id", UUID.class), rs.getObject("job_id", UUID.class),
                Phase.valueOf(rs.getString("phase")), rs.getString("runtime_instance_id"), rs.getString("runtime_release_digest"),
                rs.getString("composition_set_digest"), rs.getString("binding_set_digest"),
                rs.getObject("incarnation_id", UUID.class), rs.getString("config_digest"),
                rs.getLong("fencing_token"), rs.getString("challenge_digest"),
                rs.getTimestamp("challenged_at").toInstant());
        return new Receipt(rs.getString("receipt_schema_version"), challenge, Outcome.valueOf(rs.getString("outcome")), rs.getString("reason_code"),
                rs.getString("evidence_digest"), rs.getString("receipt_digest"), decided == null ? null : decided.toInstant());
    }

}
