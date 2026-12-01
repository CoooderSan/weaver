package io.ecochain.weaver.platform.application.conversation;

/** Domain failures of the conversation API, mapped to RFC 9457 responses. */
public class ConversationException extends RuntimeException {
    public enum Kind {
        INVALID_REQUEST,
        NOT_FOUND,
        CLOSED,
        BUSY,
        IDEMPOTENCY_CONFLICT
    }

    private final Kind kind;

    public ConversationException(Kind kind) {
        this(kind, kind.name());
    }

    public ConversationException(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }
}
