package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.application.ControlPlaneService;
import io.ecochain.weaver.platform.application.admission.RuntimeAdmissionRouter;
import io.ecochain.weaver.platform.domain.model.AgentDefinition;
import io.ecochain.weaver.platform.domain.model.AgentVersion;
import io.ecochain.weaver.platform.domain.model.Deployment;
import io.ecochain.weaver.platform.domain.model.Run;
import io.ecochain.weaver.platform.domain.model.RunEvent;
import io.ecochain.weaver.platform.domain.model.RuntimeResource;
import io.ecochain.weaver.platform.domain.model.StudioMetadata;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.UUID;

import static io.ecochain.weaver.platform.interfaces.http.ApiDtos.*;

@RestController
@RequestMapping("/api/v1")
@Validated
public class PlatformController {
    private final ControlPlaneService service;
    private final ObjectMapper json;
    private final io.ecochain.weaver.platform.application.admission.DeploymentCreationService deployments;
    private final DeploymentRequestReader deploymentRequests;
    private final EventStreamService eventStreams;
    private final RuntimeAdmissionRouter admissionRouter;

    public PlatformController(ControlPlaneService service, ObjectMapper json,
            io.ecochain.weaver.platform.application.admission.DeploymentCreationService deployments,
            DeploymentRequestReader deploymentRequests,
            EventStreamService eventStreams,
            RuntimeAdmissionRouter admissionRouter) {
        this.service = service;
        this.json = json;
        this.deployments = deployments;
        this.deploymentRequests = deploymentRequests;
        this.eventStreams = eventStreams;
        this.admissionRouter = admissionRouter;
    }

    @PostMapping("/agents")
    @ResponseStatus(HttpStatus.CREATED)
    public AgentResponse createAgent(@Valid @RequestBody CreateAgentRequest request) {
        return agent(service.createAgent(request.name(), request.description(), request.owner()));
    }

    @GetMapping("/agents")
    public AgentCollection listAgents() {
        return new AgentCollection(service.listAgents().stream().map(this::agent).toList());
    }

    @PostMapping("/agents/{agentId}/versions")
    @ResponseStatus(HttpStatus.CREATED)
    public AgentVersionResponse createAgentVersion(@PathVariable UUID agentId,
                                                   @Valid @RequestBody CreateAgentVersionRequest request) {
        return version(service.createAgentVersion(agentId, request.version(), request.artifactUri(),
                request.digest(), request.manifest()));
    }

    @GetMapping("/agents/{agentId}/versions")
    public AgentVersionCollection listAgentVersions(@PathVariable UUID agentId) {
        return new AgentVersionCollection(service.listAgentVersions(agentId).stream().map(this::version).toList());
    }

    @PostMapping("/runtimes")
    @ResponseStatus(HttpStatus.CREATED)
    public RuntimeResponse registerRuntime(@Valid @RequestBody RegisterRuntimeRequest request) {
        StudioMetadataRequest studio = request.studio();
        return runtime(service.registerRuntime(request.name(), request.adapterVersion(), request.endpoint(),
                request.capabilities(), new StudioMetadata(studio.enabled(), studio.baseUrl(),
                        studio.sessionDeepLink(), studio.navigationVersion())));
    }

    @GetMapping("/runtimes")
    public RuntimeCollection listRuntimes() {
        return new RuntimeCollection(service.listRuntimes().stream().map(this::runtime).toList());
    }

    @PostMapping("/deployments")
    public ResponseEntity<DeploymentResponse> createDeployment(jakarta.servlet.http.HttpServletRequest http) {
        var parsed=deploymentRequests.read(http);
        var request=parsed.body();
        var result = deployments.create(request.name(), request.agentVersionId(), request.runtimeId(),
                request.configuration(), request.mcpServers(), parsed.key());
        return ResponseEntity.status(result.created()?HttpStatus.CREATED:HttpStatus.OK).body(deployment(result.deployment()));
    }

    @GetMapping("/deployments")
    public DeploymentCollection listDeployments() {
        return new DeploymentCollection(service.listDeployments().stream().map(this::deployment).toList());
    }

    @PostMapping("/runs")
    public ResponseEntity<RunResponse> createRun(
            @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 255) String idempotencyKey,
            @Valid @RequestBody CreateRunRequest request) {
        var result = service.createRun(request.deploymentId(), request.input(), idempotencyKey);
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(run(result.run()));
    }

    @GetMapping("/runs/{runId}")
    public RunResponse getRun(@PathVariable UUID runId) {
        var detail = service.getRunDetail(runId);
        return RunProjection.project(detail.run(), detail.result(), detail.invocation(), json);
    }

    /**
     * JSON 批次不声明 produces，这样默认 Accept 与 application/json 仍走轮询；
     * 只有显式 text/event-stream 才进 SSE，避免通配 Accept 抢到流
     */
    @GetMapping("/runs/{runId}/events")
    public RunEventBatch listEvents(@PathVariable UUID runId,
                                    @RequestParam(defaultValue = "-1") @Min(-1) @Max(Long.MAX_VALUE) long afterCursor) {
        return new RunEventBatch(service.listEvents(runId, afterCursor).stream().map(this::event).toList());
    }

    @GetMapping(value = "/runs/{runId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamEvents(@PathVariable UUID runId,
                                   @RequestParam(defaultValue = "-1") @Min(-1) @Max(Long.MAX_VALUE) long afterCursor,
                                   @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId) {
        long cursor = EventStreamService.resolveRunCursor(lastEventId, afterCursor);
        // 先走现有鉴权与存在性检查，再挂流；关连接不等于取消 Run
        service.listEvents(runId, cursor);
        return eventStreams.subscribeRun(runId, cursor);
    }

    @PostMapping("/runs/{runId}/cancel")
    public ResponseEntity<Void> cancelRun(@PathVariable UUID runId, @Valid @RequestBody RunCancel request) {
        service.cancelRun(runId, request.requestedAt(), request.reason());
        return ResponseEntity.accepted().build();
    }

    @GetMapping("/runs/{runId}/studio-link")
    public StudioLink getStudioLink(@PathVariable UUID runId) {
        Run run = service.getRun(runId);
        RuntimeResource runtime = service.runtimeForRun(runId);
        if (run.sessionId() == null) return new StudioLink(false, null, null, false, "Session is not assigned yet");
        if (!runtime.studio().enabled()) return new StudioLink(false, null, null, false, "Studio is disabled for this Runtime");
        if (!io.ecochain.weaver.platform.application.PublicRuntimeUrls.isSafe(runtime.studio().baseUrl()))
            return new StudioLink(false, null, null, false, "Studio URL is not safe for browser navigation");
        return new StudioLink(true, runtime.studio().baseUrl(), run.sessionId(), false, null);
    }

    private AgentResponse agent(AgentDefinition value) {
        return new AgentResponse(value.id(), value.name(), value.description(), value.owner(), value.createdAt());
    }

    private AgentVersionResponse version(AgentVersion value) {
        return new AgentVersionResponse(value.id(), value.agentId(), value.version(), value.artifactUri(),
                value.digest(), read(value.manifestJson()), value.createdAt());
    }

    private RuntimeResponse runtime(RuntimeResource value) {
        return ResourceReadController.publicRuntime(value, admissionRouter);
    }

    private DeploymentResponse deployment(Deployment value) {
        return new DeploymentResponse(value.id(), value.name(), value.activeRevisionId(), value.createdAt());
    }

    private RunResponse run(Run value) {
        return RunProjection.project(value, service.getRunResult(value.id()), json);
    }

    private ApiDtos.RunEvent event(RunEvent value) {
        return new ApiDtos.RunEvent(value.runId(), value.sessionId(), value.cursor(), value.type(),
                value.occurredAt(), read(value.payloadJson()));
    }

    private JsonNode read(String value) {
        try { return json.readTree(value); }
        catch (Exception failure) { throw new IllegalStateException("stored JSON is invalid", failure); }
    }
}
