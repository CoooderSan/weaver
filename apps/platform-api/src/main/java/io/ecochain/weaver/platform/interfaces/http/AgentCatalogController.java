package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.databind.JsonNode;
import io.ecochain.weaver.platform.application.RunQueryParser;
import io.ecochain.weaver.platform.application.publication.AgentAdmissionException;
import io.ecochain.weaver.platform.application.publication.AgentHostGateway;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;

/** Covered by the existing /api/** PLATFORM_USER security boundary. */
@RestController
public final class AgentCatalogController {
    private final AgentHostGateway gateway;

    public AgentCatalogController(AgentHostGateway gateway) { this.gateway = gateway; }

    @GetMapping("/api/v1/runtimes/{runtimeId}/agent-catalog")
    public JsonNode agentCatalog(@PathVariable String runtimeId) {
        return gateway.catalog(RunQueryParser.id(runtimeId));
    }

    @ExceptionHandler(AgentAdmissionException.class)
    public ProblemDetail admissionUnavailable(AgentAdmissionException failure) {
        // A failed Host lookup never implies an empty catalog or runnable deployment.
        HttpStatus status = failure.kind() == AgentAdmissionException.Kind.NOT_APPROVED ? HttpStatus.NOT_FOUND : HttpStatus.SERVICE_UNAVAILABLE;
        ProblemDetail result = ProblemDetail.forStatusAndDetail(status,
                status == HttpStatus.NOT_FOUND ? "No approved Agent Host binding" : "Agent Host catalog unavailable");
        result.setTitle(status == HttpStatus.NOT_FOUND ? "Agent Host not approved" : "Agent Host unavailable");
        result.setType(URI.create("https://weaver.ecochain.dev/problems/agent-host-unavailable"));
        return result;
    }
}
