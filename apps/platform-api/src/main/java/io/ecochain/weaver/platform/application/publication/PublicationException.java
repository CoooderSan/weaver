package io.ecochain.weaver.platform.application.publication;

/** Stable public failure categories; never expose a document or storage/transport cause. */
public final class PublicationException extends RuntimeException {
    public enum Kind {
        INVALID_REQUEST(400, "publication-invalid-request"),
        SOURCE_NOT_APPROVED(422, "publication-source-not-approved"),
        CATALOG_STALE(409, "publication-catalog-stale"),
        IDEMPOTENCY_CONFLICT(409, "publication-idempotency-conflict"),
        VERSION_CONFLICT(409, "publication-version-conflict"),
        HOST_UNAVAILABLE(503, "publication-host-unavailable"),
        HOST_NOT_APPROVED(404, "publication-host-not-approved"),
        STATE_INTEGRITY(503, "publication-state-integrity"),
        PUBLICATION_REQUIRED(409, "managed-publication-required"),
        ADMISSION_REQUIRED(409, "managed-admission-required");

        public final int status;
        public final String code;
        Kind(int status, String code) { this.status = status; this.code = code; }
    }

    private final Kind kind;
    public PublicationException(Kind kind) { super(kind.code); this.kind = kind; }
    public Kind kind() { return kind; }
}
