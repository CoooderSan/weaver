package io.ecochain.weaver.platform.application.invocation;

public final class InvocationKeyConflictException extends RuntimeException {
    public InvocationKeyConflictException() {
        super("Invocation binding conflicts with existing resource state");
    }
}
