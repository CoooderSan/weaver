package io.ecochain.weaver.platform.infrastructure.runtime.pi;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionPort;
import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryProvider;
import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryStatePort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;

/**
 * Explicit local-development composition for the Pi HTTP host.
 *
 * <p>This bean is opt-in and deliberately separate from production Pi
 * admission. It gives the dispatcher a provider-neutral execution port while
 * keeping the host endpoint, Runtime identity and platform credential fixed
 * in one composition root. No other runtime binding path is consulted here.</p>
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "weaver.platform.pi.development.enabled", havingValue = "true")
public class PiRuntimeDevelopmentConfiguration {
    @Bean
    PiRuntimeHttpTransport piRuntimeDevelopmentTransport(
            ObjectMapper json,
            @Value("${weaver.platform.pi.development.runtime-id}") UUID runtimeId,
            @Value("${weaver.platform.pi.development.endpoint}") URI endpoint,
            @Value("${weaver.platform.public-base-url}") URI callbackBaseUrl,
            @Value("${weaver.platform.local.platform-token}") String platformToken,
            @Value("${weaver.platform.runtime.connect-timeout:PT2S}") Duration connectTimeout,
            @Value("${weaver.platform.pi.development.readiness-timeout:PT2S}") Duration readinessTimeout) {
        // runtimeId is consumed by the registration bean; retaining it in the
        // method signature ensures startup fails closed when it is malformed.
        if (runtimeId == null) throw new IllegalArgumentException("Pi development runtime id is required");
        return new PiRuntimeHttpTransport(json, endpoint, callbackBaseUrl, platformToken,
                connectTimeout, readinessTimeout, true);
    }

    @Bean
    PiRuntimeExecutionPort.Registration piRuntimeDevelopmentRegistration(
            PiRuntimeHttpTransport transport,
            @Value("${weaver.platform.pi.development.runtime-id}") UUID runtimeId,
            @Value("${weaver.platform.pi.development.dispatch-timeout:PT10S}") Duration dispatchTimeout,
            @Value("${weaver.platform.pi.development.cancel-timeout:PT10S}") Duration cancelTimeout) {
        return PiRuntimeGatewayProvider.developmentHttpHostRegistration(
                runtimeId::equals, transport, runtimeId, dispatchTimeout, cancelTimeout);
    }

    @Bean
    PiRuntimeRecoveryRegistration piRuntimeDevelopmentRecoveryRegistration(
            ObjectMapper json,
            @Value("${weaver.platform.pi.development.runtime-id}") UUID runtimeId,
            @Value("${weaver.platform.pi.development.endpoint}") URI endpoint,
            @Value("${weaver.platform.local.platform-token}") String platformToken,
            @Value("${weaver.platform.runtime.connect-timeout:PT2S}") Duration connectTimeout,
            @Value("${weaver.platform.pi.development.recovery-timeout:PT10S}") Duration recoveryTimeout) {
        return PiRuntimeRecoveryRegistration.hostOwned(runtimeId,
                new PiRuntimeHttpRecoveryTransport(json, runtimeId, endpoint, platformToken,
                        connectTimeout, recoveryTimeout));
    }

    @Bean
    PiRuntimeRecoveryProjection piRuntimeDevelopmentRecoveryProjection(
            RuntimeRecoveryStatePort state, PiRuntimeRecoveryMutation mutation) {
        return new PiRuntimeRecoveryProjection(state, mutation);
    }

    @Bean
    RuntimeRecoveryProvider piRuntimeDevelopmentRecoveryProvider(
            PiRuntimeRecoveryRegistration registration,
            PiRuntimeRecoveryProjection projection) {
        return new RuntimeRecoveryProvider("pi-development",
                registration.requireHostOwnedRecovery(), projection);
    }

    @Bean
    RuntimeExecutionPort piRuntimeDevelopmentExecutionPort(PiRuntimeExecutionPort.Registration registration) {
        return new PiRuntimeExecutionPort(registration);
    }

    /**
     * Seals the provider-neutral execution authority for revisions already
     * assigned to this exact development Runtime. Capabilities are never used
     * as authority; this explicit development-only composition step is the
     * only writer for Pi bindings.
     */
    @Bean
    PiDevelopmentExecutionBindingInitializer piDevelopmentExecutionBindingInitializer(
            JdbcTemplate jdbc,
            @Value("${weaver.platform.pi.development.runtime-id}") UUID runtimeId) {
        return new PiDevelopmentExecutionBindingInitializer(jdbc, runtimeId);
    }

    static final class PiDevelopmentExecutionBindingInitializer {
        private final JdbcTemplate jdbc;

        PiDevelopmentExecutionBindingInitializer(JdbcTemplate jdbc, UUID runtimeId) {
            this.jdbc = jdbc;
            if (runtimeId == null) throw new IllegalArgumentException("Pi development runtime id is required");
            initialize(runtimeId);
        }

        private void initialize(UUID runtimeId) {
            Boolean runtimeExists = jdbc.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM runtime_registration WHERE id=?)", Boolean.class, runtimeId);
            if (!Boolean.TRUE.equals(runtimeExists)) {
                throw new IllegalStateException("Pi development runtime registration is missing: " + runtimeId);
            }
            initializeAdmission(runtimeId);
            jdbc.query("""
                    SELECT id,deployment_id,agent_version_id,runtime_id
                    FROM deployment_revision
                    WHERE runtime_id=?
                    ORDER BY created_at,id
                    """, (rs, ignored) -> {
                UUID revisionId = rs.getObject("id", UUID.class);
                UUID deploymentId = rs.getObject("deployment_id", UUID.class);
                UUID agentVersionId = rs.getObject("agent_version_id", UUID.class);
                UUID actualRuntimeId = rs.getObject("runtime_id", UUID.class);
                if (!runtimeId.equals(actualRuntimeId)) {
                    throw new IllegalStateException("Pi development revision runtime mismatch: " + revisionId);
                }
                String provider = "pi-development";
                String digest = bindingDigest(revisionId, deploymentId, agentVersionId, runtimeId, provider);
                jdbc.update("""
                        INSERT INTO runtime_execution_binding(
                          deployment_revision_id,deployment_id,agent_version_id,runtime_id,provider,binding_digest)
                        VALUES (?, ?, ?, ?, ?, ?)
                        ON CONFLICT (deployment_revision_id) DO NOTHING
                        """, revisionId, deploymentId, agentVersionId, runtimeId, provider, digest);
                var binding = jdbc.queryForMap("""
                        SELECT deployment_id,agent_version_id,runtime_id,provider,binding_digest
                        FROM runtime_execution_binding WHERE deployment_revision_id=?
                        """, revisionId);
                if (!deploymentId.equals(binding.get("deployment_id"))
                        || !agentVersionId.equals(binding.get("agent_version_id"))
                        || !runtimeId.equals(binding.get("runtime_id"))
                        || !provider.equals(binding.get("provider"))
                        || !digest.equals(binding.get("binding_digest"))) {
                    throw new IllegalStateException("Pi development execution binding mismatch: " + revisionId);
                }
                return null;
            }, runtimeId);
        }

        /**
         * Development composition does not receive the runtime heartbeat used
         * by managed installations to create this row. Seed only a missing
         * row, and only when there is no managed installation state. An
         * existing BLOCKED or DRAINING row is deliberately left untouched so
         * this development-only hook cannot reopen an admitted runtime.
         */
        private void initializeAdmission(UUID runtimeId) {
            jdbc.update("""
                    INSERT INTO runtime_execution_admission(
                      runtime_id,admission_state,fencing_token,updated_at)
                    SELECT ?, 'OPEN', 0, clock_timestamp()
                    WHERE NOT EXISTS (
                      SELECT 1 FROM runtime_installed_agent WHERE runtime_id=?
                    ) AND NOT EXISTS (
                      SELECT 1 FROM runtime_installation_job WHERE runtime_id=?
                    ) AND NOT EXISTS (
                      SELECT 1 FROM runtime_catalog_generation WHERE runtime_id=?
                    )
                    ON CONFLICT (runtime_id) DO NOTHING
                    """, runtimeId, runtimeId, runtimeId, runtimeId);
            Boolean admissionExists = jdbc.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM runtime_execution_admission WHERE runtime_id=?)",
                    Boolean.class, runtimeId);
            if (!Boolean.TRUE.equals(admissionExists)) {
                throw new IllegalStateException(
                        "Pi development runtime admission is not initialized because managed installation state exists: "
                                + runtimeId);
            }
        }

        private static String bindingDigest(UUID revisionId, UUID deploymentId, UUID agentVersionId,
                UUID runtimeId, String provider) {
            String canonical = "{\"agentVersionId\":\"" + agentVersionId
                    + "\",\"deploymentId\":\"" + deploymentId
                    + "\",\"deploymentRevisionId\":\"" + revisionId
                    + "\",\"provider\":\"" + provider
                    + "\",\"runtimeId\":\"" + runtimeId + "\"}";
            try {
                return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                        .digest(canonical.getBytes(StandardCharsets.UTF_8)));
            } catch (Exception error) {
                throw new IllegalStateException("Unable to digest Pi development execution binding", error);
            }
        }
    }
}
