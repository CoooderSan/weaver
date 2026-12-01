package io.ecochain.weaver.platform.application.admission;

public final class DeploymentAdmissionException extends RuntimeException {
    public enum Kind {
        INVALID_REQUEST(400, "deployment-invalid-request"),
        /** Managed admission writes a row keyed by this header; legacy deployments may omit it. */
        IDEMPOTENCY_KEY_REQUIRED(400, "deployment-idempotency-key-required"),
        IDEMPOTENCY_CONFLICT(409, "deployment-idempotency-conflict"),
        SOURCE_MISMATCH(409, "deployment-source-mismatch"),
        CATALOG_STALE(409, "deployment-catalog-stale"),
        POLICY_NOT_APPROVED(422, "deployment-policy-not-approved"),
        HOST_UNAVAILABLE(503, "deployment-host-unavailable"),
        HOST_NOT_APPROVED(409, "deployment-host-not-approved"),
        NOT_READY(409, "managed-admission-required"),
        STATE_INTEGRITY(503, "deployment-state-integrity");
        public final int status;
        public final String code;
        Kind(int status, String code) { this.status = status; this.code = code; }
    }
    private final Kind kind;
    public DeploymentAdmissionException(Kind kind) { super(kind.code); this.kind = kind; }
    public Kind kind() { return kind; }
}
