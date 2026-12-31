package io.ecochain.weaver.platform.infrastructure.runtime.pi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.application.publication.AgentAdmissionException;
import io.ecochain.weaver.platform.application.publication.AgentHostGatewayProvider;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Reads the agent catalog from a Pi runtime over its own HTTP surface.
 *
 * <p>Publication admits an agent against the catalog of the runtime that will execute it, so a
 * remote runtime host must still be able to answer. This gateway covers the provider where the
 * host is a separate process.</p>
 */
@Component
public final class PiAgentHostGateway implements AgentHostGatewayProvider {
    private static final String AUTHORIZATION = "Authorization";
    private static final String BEARER = "Bearer ";
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final HttpClient http;
    private final String platformToken;

    public PiAgentHostGateway(JdbcTemplate jdbc, ObjectMapper json,
                              @org.springframework.beans.factory.annotation.Value(
                                      "${weaver.platform.local.platform-token}") String platformToken,
                              @org.springframework.beans.factory.annotation.Value(
                                      "${weaver.platform.runtime.connect-timeout:PT2S}") Duration connectTimeout) {
        this.jdbc = jdbc;
        this.json = json;
        this.platformToken = platformToken;
        this.http = HttpClient.newBuilder().connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER).build();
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
    public JsonNode catalog(UUID runtimeId) {
        String endpoint = endpoint(runtimeId);
        try {
            var request = HttpRequest.newBuilder(URI.create(endpoint + "/runtime/v1/catalog"))
                    .timeout(Duration.ofSeconds(5))
                    .header(AUTHORIZATION, BEARER + platformToken)
                    .GET()
                    .build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 500 || response.statusCode() == 408 || response.statusCode() == 429) {
                throw new AgentAdmissionException(AgentAdmissionException.Kind.UNAVAILABLE, true);
            }
            if (response.statusCode() == 401 || response.statusCode() == 403) {
                throw new AgentAdmissionException(AgentAdmissionException.Kind.NOT_APPROVED, false);
            }
            if (response.statusCode() == 404) {
                throw new AgentAdmissionException(AgentAdmissionException.Kind.NOT_APPROVED, false);
            }
            if (response.statusCode() != 200) {
                throw new AgentAdmissionException(AgentAdmissionException.Kind.INVALID_RESPONSE, true);
            }
            JsonNode catalog = json.readTree(response.body());
            if (catalog == null || !catalog.isObject() || !catalog.hasNonNull("catalogDigest")) {
                throw new AgentAdmissionException(AgentAdmissionException.Kind.INVALID_RESPONSE, false);
            }
            return catalog;
        } catch (java.io.IOException failure) {
            throw new AgentAdmissionException(AgentAdmissionException.Kind.UNAVAILABLE, true);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AgentAdmissionException(AgentAdmissionException.Kind.UNAVAILABLE, true);
        }
    }

    /** Installs the admission bundle; the host answers with the receipt the platform verifies. */
    @Override
    public Installation put(UUID runtimeId, String canonicalBundle) {
        String endpoint = endpoint(runtimeId);
        try {
            var request = HttpRequest.newBuilder(URI.create(endpoint + "/runtime/v1/admission"))
                    // A cold code snapshot can require thousands of file checks. Stay below
                    // the admission worker's 90-second lease, leaving time for catalog reads.
                    .timeout(Duration.ofSeconds(60))
                    .header(AUTHORIZATION, BEARER + platformToken)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(canonicalBundle))
                    .build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 409) {
                throw new AgentAdmissionException(AgentAdmissionException.Kind.CONFLICT, false);
            }
            if (response.statusCode() >= 500 || response.statusCode() == 408 || response.statusCode() == 429) {
                // Transient artifact store/cache failure. Reconcile by receipt on retry.
                throw new AgentAdmissionException(AgentAdmissionException.Kind.UNAVAILABLE, true);
            }
            if (response.statusCode() == 422) {
                throw new AgentAdmissionException(AgentAdmissionException.Kind.REJECTED, false);
            }
            if (response.statusCode() != 200) {
                throw new AgentAdmissionException(AgentAdmissionException.Kind.INVALID_RESPONSE, true);
            }
            JsonNode receipt = json.readTree(response.body());
            if (receipt == null || !receipt.isObject()) {
                throw new AgentAdmissionException(AgentAdmissionException.Kind.INVALID_RESPONSE, false);
            }
            return new Installation(true, receipt);
        } catch (java.io.IOException failure) {
            // The write may have landed; the caller decides whether to retry by receipt.
            throw new AgentAdmissionException(AgentAdmissionException.Kind.UNAVAILABLE, true);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AgentAdmissionException(AgentAdmissionException.Kind.UNAVAILABLE, true);
        }
    }

    @Override
    public JsonNode get(UUID runtimeId, String canonicalBundle) {
        String endpoint = endpoint(runtimeId);
        String revision = revisionOf(canonicalBundle);
        try {
            var request = HttpRequest.newBuilder(URI.create(endpoint + "/runtime/v1/admission/" + revision))
                    .timeout(Duration.ofSeconds(5))
                    .header(AUTHORIZATION, BEARER + platformToken)
                    .GET()
                    .build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 422) {
                throw new AgentAdmissionException(AgentAdmissionException.Kind.NOT_APPROVED, false);
            }
            if (response.statusCode() == 404) {
                throw new AgentAdmissionException(AgentAdmissionException.Kind.MISSING, false);
            }
            if (response.statusCode() != 200) {
                throw new AgentAdmissionException(AgentAdmissionException.Kind.UNAVAILABLE, true);
            }
            return json.readTree(response.body());
        } catch (java.io.IOException failure) {
            throw new AgentAdmissionException(AgentAdmissionException.Kind.UNAVAILABLE, true);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AgentAdmissionException(AgentAdmissionException.Kind.UNAVAILABLE, true);
        }
    }

    private String revisionOf(String canonicalBundle) {
        try {
            var revision = json.readTree(canonicalBundle).path("deploymentRevisionId").asText(null);
            if (revision == null || !revision.matches("[0-9a-f-]{36}")) {
                throw new AgentAdmissionException(AgentAdmissionException.Kind.INVALID_REQUEST, false);
            }
            return revision;
        } catch (java.io.IOException failure) {
            throw new AgentAdmissionException(AgentAdmissionException.Kind.INVALID_REQUEST, false);
        }
    }

    private String endpoint(UUID runtimeId) {
        var rows = jdbc.queryForList(
                "SELECT endpoint FROM runtime_registration WHERE id=?", String.class, runtimeId);
        if (rows.isEmpty()) throw new AgentAdmissionException(AgentAdmissionException.Kind.NOT_APPROVED, false);
        String endpoint = rows.getFirst();
        // Plain suffix trimming: a regex here is a needless backtracking surface on a value that
        // comes from operator configuration.
        while (endpoint.length() > 1 && endpoint.endsWith("/")) {
            endpoint = endpoint.substring(0, endpoint.length() - 1);
        }
        return endpoint;
    }
}
