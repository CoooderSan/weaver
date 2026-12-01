package io.ecochain.weaver.platform.infrastructure.runtime.pi;

import io.ecochain.weaver.platform.application.admission.RuntimeAdmissionRouter;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Pi admits deployments declaratively (version-dependent); it never uses a trusted-installed path. */
@Component
public final class PiRuntimeAdmissionRouter implements RuntimeAdmissionRouter {
    @Override
    public boolean requiresTrustedInstalledAdmission(UUID runtimeId) {
        return false;
    }
}
