package io.ecochain.weaver.platform.infrastructure.runtime.pi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.ecochain.weaver.platform.application.publication.AgentAdmissionException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The gateway is the platform's only view of a Pi runtime's catalog and admission surface; each
 * transport outcome has to map to a distinct admission kind or the caller cannot tell "not
 * installed" from "host is down".
 */
class PiAgentHostGatewayTest {
    private final ObjectMapper json = new ObjectMapper();
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final UUID runtimeId = UUID.randomUUID();
    private final String revision = UUID.randomUUID().toString();
    private final String bundleJson = "{\"deploymentRevisionId\":\"" + revision + "\"}";
    private HttpServer server;
    private PiAgentHostGateway gateway;
    private String origin;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        origin = "http://127.0.0.1:" + server.getAddress().getPort();
        when(jdbc.queryForList(anyString(), eq(String.class), eq(runtimeId))).thenReturn(List.of(origin + "/"));
        gateway = new PiAgentHostGateway(jdbc, json, "token", Duration.ofSeconds(2));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void readsTheCatalogAndTrimsTheConfiguredEndpoint() {
        reply("/runtime/v1/catalog", 200, "{\"catalogDigest\":\"sha256:" + "a".repeat(64) + "\"}");

        assertThat(gateway.catalog(runtimeId).path("catalogDigest").asText()).startsWith("sha256:");
    }

    @Test
    void aRefusedCatalogIsNotAnEmptyCatalog() throws Exception {
        reply("/runtime/v1/catalog", 401, "{}");
        assertThatThrownBy(() -> gateway.catalog(runtimeId))
                .isInstanceOf(AgentAdmissionException.class)
                .hasMessageContaining("NOT_APPROVED");

        server.removeContext("/runtime/v1/catalog");
        reply("/runtime/v1/catalog", 500, "{}");
        assertThatThrownBy(() -> gateway.catalog(runtimeId))
                .isInstanceOf(AgentAdmissionException.class)
                .hasMessageContaining("UNAVAILABLE");
    }

    @Test
    void classifiesBadGatewayAsTemporary() {
        reply("/runtime/v1/catalog", 502, "{}");
        assertThatThrownBy(() -> gateway.catalog(runtimeId)).hasMessageContaining("UNAVAILABLE");
    }

    @Test
    void classifiesGatewayTimeoutAsTemporary() {
        reply("/runtime/v1/catalog", 504, "{}");
        assertThatThrownBy(() -> gateway.catalog(runtimeId)).hasMessageContaining("UNAVAILABLE");
    }

    @Test
    void distinguishesTemporaryCatalogOutageFromRevokedReceipt() {
        reply("/runtime/v1/catalog", 503, "{}");
        assertThatThrownBy(() -> gateway.catalog(runtimeId)).hasMessageContaining("UNAVAILABLE");
        reply("/runtime/v1/admission/" + revision, 422, "{}");
        assertThatThrownBy(() -> gateway.get(runtimeId, bundle())).hasMessageContaining("NOT_APPROVED");
    }

    @Test
    void aCatalogWithoutADigestIsInvalid() {
        reply("/runtime/v1/catalog", 200, "{}");
        assertThatThrownBy(() -> gateway.catalog(runtimeId)).hasMessageContaining("INVALID_RESPONSE");
    }

    @Test
    void installsTheBundleAndMapsEachWriteOutcome() throws Exception {
        reply("/runtime/v1/admission", 200, "{\"admittedAt\":\"2026-10-22T00:00:00.000Z\"}");
        assertThat(gateway.put(runtimeId, bundle()).receipt().path("admittedAt").asText()).isNotBlank();

        server.removeContext("/runtime/v1/admission");
        reply("/runtime/v1/admission", 409, "{}");
        assertThatThrownBy(() -> gateway.put(runtimeId, bundle())).hasMessageContaining("CONFLICT");

        server.removeContext("/runtime/v1/admission");
        reply("/runtime/v1/admission", 503, "{\"code\":\"artifact-unavailable\"}");
        assertThatThrownBy(() -> gateway.put(runtimeId, bundle())).hasMessageContaining("UNAVAILABLE");

        server.removeContext("/runtime/v1/admission");
        reply("/runtime/v1/admission", 422, "{}");
        assertThatThrownBy(() -> gateway.put(runtimeId, bundle())).hasMessageContaining("REJECTED");
    }

    @Test
    void readsAReceiptBackAndTreats404AsNotInstalled() throws Exception {
        reply("/runtime/v1/admission/" + revision, 200, "{\"admittedAt\":\"2026-10-22T00:00:00.000Z\"}");
        assertThat(gateway.get(runtimeId, bundle()).path("admittedAt").asText()).isNotBlank();

        server.removeContext("/runtime/v1/admission/" + revision);
        reply("/runtime/v1/admission/" + revision, 404, "{}");
        assertThatThrownBy(() -> gateway.get(runtimeId, bundle())).hasMessageContaining("MISSING");
    }

    @Test
    void anUnknownRuntimeIsNotApproved() {
        when(jdbc.queryForList(anyString(), eq(String.class), eq(runtimeId))).thenReturn(List.of());
        assertThatThrownBy(() -> gateway.catalog(runtimeId)).hasMessageContaining("NOT_APPROVED");
    }

    private String bundle() {
        return bundleJson;
    }

    private void reply(String path, int status, String body) {
        server.createContext(path, exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
    }
}
