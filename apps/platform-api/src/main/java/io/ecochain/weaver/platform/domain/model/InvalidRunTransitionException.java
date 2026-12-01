package io.ecochain.weaver.platform.domain.model;

public final class InvalidRunTransitionException extends IllegalStateException {
    public InvalidRunTransitionException(RunStatus source, RunStatus target) {
        super("run cannot transition from " + source + " to " + target);
    }
}
