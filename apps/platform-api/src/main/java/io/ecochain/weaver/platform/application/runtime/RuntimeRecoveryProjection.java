package io.ecochain.weaver.platform.application.runtime;

import java.time.Instant;

/** Projects trusted provider recovery facts into the Weaver Run lifecycle. */
public interface RuntimeRecoveryProjection {
    void project(RuntimeRecoveryPort.RecoveryResult recovery, Instant observedAt);
}
