package io.ecochain.weaver.platform.interfaces.http;

import io.ecochain.weaver.platform.application.PlatformReadService;
import io.ecochain.weaver.platform.application.admission.RuntimeAdmissionRouter;
import io.ecochain.weaver.platform.application.PublicRuntimeUrls;
import io.ecochain.weaver.platform.application.RunQueryParser;
import io.ecochain.weaver.platform.domain.model.RunSummary;
import io.ecochain.weaver.platform.domain.model.RuntimeResource;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import static io.ecochain.weaver.platform.interfaces.http.ApiDtos.*;

@RestController
@RequestMapping("/api/v1")
public class ResourceReadController {
    private final PlatformReadService service;
    private final RuntimeAdmissionRouter admissionRouter;

    public ResourceReadController(PlatformReadService service, RuntimeAdmissionRouter admissionRouter) {
        this.service = service;
        this.admissionRouter = admissionRouter;
    }

    @GetMapping("/runs")
    public PlatformReadService.RunCollection queryRuns(@RequestParam MultiValueMap<String, String> params) {
        if (params.values().stream().anyMatch(values -> values.size() != 1))
            throw new IllegalArgumentException("Duplicate Runs query parameter");
        return service.listRuns(params.toSingleValueMap());
    }

    @GetMapping("/runs/{runId}/lineage")
    public RunSummary runLineage(@PathVariable String runId) { return service.getLineage(RunQueryParser.id(runId)); }

    @GetMapping("/agents/{agentId}")
    public AgentResponse agentDetail(@PathVariable String agentId) {
        var a = service.getAgent(RunQueryParser.id(agentId));
        return new AgentResponse(a.id(),a.name(),a.description(),a.owner(),a.createdAt());
    }

    @GetMapping("/runtimes/{runtimeId}")
    public RuntimeResponse runtimeDetail(@PathVariable String runtimeId) {
        return publicRuntime(service.getRuntime(RunQueryParser.id(runtimeId)), admissionRouter);
    }

    @GetMapping("/deployments/{deploymentId}")
    public PlatformReadService.DeploymentDetail deploymentDetail(@PathVariable String deploymentId) {
        return service.getDeployment(RunQueryParser.id(deploymentId));
    }

    static RuntimeResponse publicRuntime(RuntimeResource value, RuntimeAdmissionRouter admissionRouter) {
        var studio = value.studio();
        boolean studioSafe = studio.enabled() && PublicRuntimeUrls.isSafe(studio.baseUrl());
        return new RuntimeResponse(value.name(),value.adapterVersion(),PublicRuntimeUrls.publicEndpoint(value.endpoint()),
                value.capabilities(),new StudioMetadataRequest(studioSafe,studioSafe ? studio.baseUrl() : null,
                studioSafe ? studio.sessionDeepLink() : "none",studioSafe ? studio.navigationVersion() : null),
                value.id(),value.health(),value.lastHeartbeatAt(),value.createdAt(),
                admissionRouter.requiresTrustedInstalledAdmission(value.id()) ? "trusted-installed" : "version-dependent");
    }
}
