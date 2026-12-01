package io.ecochain.weaver.platform.interfaces.http;

import io.ecochain.weaver.platform.application.admission.*;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;

@RestController
public final class DeploymentAdmissionController {
    private final DeploymentCreationService service;
    public DeploymentAdmissionController(DeploymentCreationService service) { this.service=service; }
    @GetMapping("/api/v1/deployments/{id}/admission")
    public DeploymentAdmissions.View get(@PathVariable UUID id) { return service.view(id); }
    @PostMapping("/api/v1/deployments/{id}/admission/retry")
    public DeploymentAdmissions.View retry(@PathVariable UUID id) { return service.retry(id); }
}
