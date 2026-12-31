package io.ecochain.weaver.platform.infrastructure.runtime.pi;

import com.fasterxml.jackson.databind.JsonNode;
import io.ecochain.weaver.platform.application.admission.ManagedRuntimeAuthority;
import io.ecochain.weaver.platform.application.publication.AgentAdmissionException;
import io.ecochain.weaver.platform.application.publication.WeaverCanonicalJson;
import java.net.URI;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Admission authority for a runtime that owns its own host state.
 *
 * <p>The runtime is the only place that knows which lineage currently holds its state and which
 * releases it can run, so the binding is derived from the catalog it advertises rather than from
 * an operator declaration the platform would have to keep in sync.</p>
 */
@Component
public final class PiManagedRuntimeAuthority implements ManagedRuntimeAuthority {
    private final JdbcTemplate jdbc;
    private final PiAgentHostGateway catalogs;

    public PiManagedRuntimeAuthority(JdbcTemplate jdbc, PiAgentHostGateway catalogs) {
        this.jdbc = jdbc;
        this.catalogs = catalogs;
    }

    @Override
    public Binding authority(UUID runtimeId) {
        List<String> endpoints = jdbc.queryForList(
                "SELECT endpoint FROM runtime_registration WHERE id=?", String.class, runtimeId);
        if (endpoints.isEmpty()) {
            throw new AgentAdmissionException(AgentAdmissionException.Kind.NOT_APPROVED, false);
        }
        JsonNode catalog = catalogs.catalog(runtimeId);
        String lineage = catalog.path("hostStateLineageId").asText(null);
        if (lineage == null || !lineage.matches("[0-9a-f-]{36}")) {
            throw new AgentAdmissionException(AgentAdmissionException.Kind.INVALID_RESPONSE, false);
        }
        Set<String> releases = new HashSet<>();
        for (JsonNode composition : catalog.path("compositions")) {
            String release = composition.path("runtimeReleaseDigest").asText(null);
            if (release != null) releases.add(release);
        }
        if (releases.isEmpty()) {
            throw new AgentAdmissionException(AgentAdmissionException.Kind.NOT_APPROVED, false);
        }
        return new Binding(URI.create(endpoints.getFirst()), UUID.fromString(lineage), releases, WeaverCanonicalJson.serialize(catalog));
    }
}
