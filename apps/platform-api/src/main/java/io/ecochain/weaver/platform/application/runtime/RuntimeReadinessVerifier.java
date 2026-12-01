package io.ecochain.weaver.platform.application.runtime;

import io.ecochain.weaver.platform.domain.model.RuntimeReadiness.Challenge;

/** Host adapter boundary. Verification must not create a model turn or user execution. */
@FunctionalInterface
public interface RuntimeReadinessVerifier {
    /** Returns READY or REJECTED. An exception is persisted as UNKNOWN by the caller. */
    Verification verify(Challenge challenge);

    record Verification(io.ecochain.weaver.platform.domain.model.RuntimeReadiness.Outcome outcome,
                        String reasonCode, String evidenceDigest) {}
}
