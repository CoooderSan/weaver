package io.ecochain.weaver.platform.infrastructure.runtime.pi;

import io.ecochain.weaver.platform.application.admission.ManagedRuntimeAuthority;
import io.ecochain.weaver.platform.application.admission.RuntimeAuthorityProvider;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Pi owns a runtime when its execution binding or its adapter says so. */
@Component
public final class PiRuntimeAuthorityProvider implements RuntimeAuthorityProvider {
    private final JdbcTemplate jdbc;
    private final PiManagedRuntimeAuthority authority;

    public PiRuntimeAuthorityProvider(JdbcTemplate jdbc, PiManagedRuntimeAuthority authority) {
        this.jdbc = jdbc;
        this.authority = authority;
    }

    @Override
    public boolean supports(UUID runtimeId) {
        var providers = jdbc.queryForList(
                "SELECT DISTINCT provider FROM runtime_execution_binding WHERE runtime_id=?", String.class, runtimeId);
        if (providers.stream().anyMatch(provider -> provider.startsWith("pi"))) return true;
        if (!providers.isEmpty()) return false;
        var adapters = jdbc.queryForList(
                "SELECT adapter_version FROM runtime_registration WHERE id=?", String.class, runtimeId);
        return adapters.stream().anyMatch(adapter -> adapter != null && adapter.startsWith("pi"));
    }

    @Override
    public ManagedRuntimeAuthority.Binding authority(UUID runtimeId) {
        return authority.authority(runtimeId);
    }
}
