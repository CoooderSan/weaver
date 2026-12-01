package io.ecochain.weaver.platform.application.pool;

import io.ecochain.weaver.platform.domain.repository.RuntimeHostAdmissionReceiptRepository;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * 平台权威准入回执：host 写入后任意副本可读（Intent R1）
 */
@Service
public class RuntimeHostAdmissionReceiptService {
    private final RuntimeHostAdmissionReceiptRepository receipts;
    private final Clock clock;

    /**
     * @param receipts 投影仓储；不可空
     * @param clock 时钟；不可空
     */
    public RuntimeHostAdmissionReceiptService(RuntimeHostAdmissionReceiptRepository receipts, Clock clock) {
        this.receipts = receipts;
        this.clock = clock;
    }

    /**
     * 读取 canonical 回执 JSON
     *
     * @param runtimeId Runtime；不可空
     * @param deploymentRevisionId 修订；不可空
     * @return 回执 JSON
     */
    public Optional<String> find(UUID runtimeId, UUID deploymentRevisionId) {
        return receipts.find(
                Objects.requireNonNull(runtimeId, "runtimeId"),
                Objects.requireNonNull(deploymentRevisionId, "deploymentRevisionId"));
    }

    /**
     * host 上报回执；若平台已有则返回既有权威值
     *
     * @param runtimeId Runtime；不可空
     * @param deploymentRevisionId 修订；不可空
     * @param receiptCanonical 回执 JSON；不可空
     * @param admittedAt 回执 admittedAt；不可空
     * @return 平台权威回执 JSON
     */
    public String registerOrResolve(UUID runtimeId, UUID deploymentRevisionId, String receiptCanonical,
                                    Instant admittedAt) {
        return receipts.upsertCanonical(
                Objects.requireNonNull(runtimeId, "runtimeId"),
                Objects.requireNonNull(deploymentRevisionId, "deploymentRevisionId"),
                Objects.requireNonNull(receiptCanonical, "receiptCanonical"),
                Objects.requireNonNull(admittedAt, "admittedAt"),
                Instant.now(clock));
    }
}
