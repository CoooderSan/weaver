package io.ecochain.weaver.platform.infrastructure.persistence.repository;

public final class IdempotencyConflictException extends IllegalStateException {
    public IdempotencyConflictException() {
        super("idempotency key was already used with a different request");
    }
}
