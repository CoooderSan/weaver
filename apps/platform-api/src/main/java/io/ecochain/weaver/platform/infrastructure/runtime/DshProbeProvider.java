package io.ecochain.weaver.platform.infrastructure.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import io.ecochain.weaver.platform.application.admission.ManagedRuntimeAuthority;
import io.ecochain.weaver.platform.application.admission.RuntimeAuthorityProvider;
import io.ecochain.weaver.platform.application.publication.AgentHostGatewayProvider;
import io.ecochain.weaver.platform.infrastructure.runtime.pi.PiAgentHostGateway;
import io.ecochain.weaver.platform.infrastructure.runtime.pi.PiManagedRuntimeAuthority;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Test-only Direct Host registration for the standalone DSH acceptance runner.
 * Shares the catalog/receipt HTTP protocol without claiming a Pi execution binding.
 */
@Component
@Profile("local")
@ConditionalOnProperty(name = "weaver.platform.dsh-probe.enabled", havingValue = "true")
final class DshProbeProvider implements AgentHostGatewayProvider, RuntimeAuthorityProvider {
    private final JdbcTemplate jdbc;
    private final PiAgentHostGateway http;
    private final PiManagedRuntimeAuthority authority;

    DshProbeProvider(JdbcTemplate jdbc, PiAgentHostGateway http, PiManagedRuntimeAuthority authority) {
        this.jdbc = jdbc;
        this.http = http;
        this.authority = authority;
    }

    @Override
    public boolean supports(UUID runtimeId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM runtime_registration r
                    WHERE r.id = ? AND r.adapter_version = 'dsh-headless-0.2.2-rc.5'
                    AND r.endpoint ~ '^http://127[.]0[.]0[.]1:[0-9]{1,5}$'
                    AND r.capabilities @> '["dsh-probe"]'::jsonb
                    AND NOT EXISTS (SELECT 1 FROM runtime_execution_binding b WHERE b.runtime_id = r.id)
                )
                """, Boolean.class, runtimeId));
    }

    @Override
    public ManagedRuntimeAuthority.Binding authority(UUID runtimeId) {
        return authority.authority(runtimeId);
    }

    @Override
    public JsonNode catalog(UUID runtimeId) {
        return http.catalog(runtimeId);
    }

    @Override
    public Installation put(UUID runtimeId, String canonicalBundle) {
        return http.put(runtimeId, canonicalBundle);
    }

    @Override
    public JsonNode get(UUID runtimeId, String canonicalBundle) {
        return http.get(runtimeId, canonicalBundle);
    }
}
