package io.ecochain.weaver.platform.application.publication;

/** Safe boundary error. Never retain response text, endpoint, credential or transport cause. */
public final class AgentAdmissionException extends RuntimeException {
    public enum Kind { NOT_APPROVED, INVALID_REQUEST, MISSING, CONFLICT, REJECTED, UNAVAILABLE, INVALID_RESPONSE }

    private final Kind kind;
    private final boolean writeOutcomeUnknown;

    public AgentAdmissionException(Kind kind, boolean writeOutcomeUnknown) {
        super("Agent Host admission: " + kind.name());
        this.kind = kind;
        this.writeOutcomeUnknown = writeOutcomeUnknown;
    }

    public Kind kind() { return kind; }
    public boolean writeOutcomeUnknown() { return writeOutcomeUnknown; }
}
