package io.ecochain.weaver.platform.application.template;

/** Sanitized template-specific failures; no prompt or underlying SQL/transport details. */
public final class TemplateException extends RuntimeException {
    public enum Kind {
        INVALID_REQUEST(400), REVISION_CONFLICT(409), IDEMPOTENCY_CONFLICT(409), VERSION_CONFLICT(409),
        CATALOG_STALE(409), SOURCE_NOT_APPROVED(422), HOST_NOT_APPROVED(404), HOST_UNAVAILABLE(503), STATE_INTEGRITY(503);
        public final int status;
        Kind(int status) { this.status = status; }
        public String code() { return "template-" + name().toLowerCase(java.util.Locale.ROOT).replace('_','-'); }
    }
    private final Kind kind;
    public TemplateException(Kind kind) { super(kind.code()); this.kind = kind; }
    public Kind kind() { return kind; }
}
