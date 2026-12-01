package io.ecochain.weaver.platform.application.admission;

import java.util.UUID;

/** Provider-neutral admission-mode decision for a runtime. */
public interface RuntimeAdmissionRouter {
    /** True when the runtime admits deployments through a trusted-installed path (not declarative). */
    boolean requiresTrustedInstalledAdmission(UUID runtimeId);
}
