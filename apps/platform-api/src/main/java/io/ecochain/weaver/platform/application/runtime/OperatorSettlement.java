package io.ecochain.weaver.platform.application.runtime;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Provider-neutral durable decision for an uncertain runtime dispatch. */
public final class OperatorSettlement {
    public enum Decision { SETTLED, RELEASED }

    public record Request(String idempotencyKey, UUID runId, UUID runtimeId, long fencingToken,
                          String actor, String reason, String evidenceDigest, Decision decision,
                          Instant createdAt) {
        public Request {
            if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 255
                    || idempotencyKey.codePoints().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException("invalid-settlement-idempotency-key");
            Objects.requireNonNull(runId, "runId");
            Objects.requireNonNull(runtimeId, "runtimeId");
            if (fencingToken <= 0) throw new IllegalArgumentException("invalid-settlement-fence");
            if (actor == null || actor.isBlank() || actor.length() > 255 || actor.codePoints().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException("invalid-settlement-actor");
            if (reason == null || reason.isBlank() || reason.length() > 512 || reason.codePoints().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException("invalid-settlement-reason");
            if (evidenceDigest == null || !evidenceDigest.matches("sha256:[a-f0-9]{64}"))
                throw new IllegalArgumentException("invalid-settlement-evidence-digest");
            Objects.requireNonNull(decision, "decision");
            Objects.requireNonNull(createdAt, "createdAt");
        }
    }

    public record Receipt(String idempotencyKey, UUID runId, UUID runtimeId, long fencingToken,
                          String actor, String reason, String evidenceDigest, Decision decision,
                          Instant createdAt) {}
}
