package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class ApiDtos {
    private ApiDtos() {}

    public record CreateAgentRequest(@NotBlank @Size(max=160) String name,
                                     @Size(max=4000) String description,
                                     @NotBlank @Size(max=255) String owner) {}
    public record AgentResponse(UUID id, String name, String description, String owner, Instant createdAt) {}
    public record AgentCollection(List<AgentResponse> items) {}
    public record CreateAgentVersionRequest(@NotBlank @Size(max=100) String version,
                                            @NotNull URI artifactUri,
                                            @NotBlank @Pattern(regexp="sha256:[a-f0-9]{64}") String digest,
                                            @NotNull JsonNode manifest) {}
    public record AgentVersionResponse(UUID id, UUID agentId, String version, URI artifactUri,
                                       String digest, JsonNode manifest, Instant createdAt) {}
    public record AgentVersionCollection(List<AgentVersionResponse> items) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record StudioMetadataRequest(boolean enabled, URI baseUrl,
                                        @NotBlank String sessionDeepLink, String navigationVersion) {}
    public record RegisterRuntimeRequest(@NotBlank @Size(max=160) String name,
                                         @NotBlank @Size(max=100) String adapterVersion,
                                         @NotNull URI endpoint,
                                         @NotNull List<@NotBlank String> capabilities,
                                         @NotNull @Valid StudioMetadataRequest studio) {}
    public record RuntimeResponse(String name, String adapterVersion, URI endpoint,
                                  List<String> capabilities, StudioMetadataRequest studio,
                                  UUID id, String health, Instant lastHeartbeatAt, Instant createdAt,
                                  String deploymentAdmission) {}
    public record RuntimeCollection(List<RuntimeResponse> items) {}
    public record RuntimeHeartbeat(@NotNull Instant observedAt, @NotBlank String health,
                                   @NotBlank String adapterVersion,
                                   @NotNull List<@NotBlank String> capabilities,
                                   @NotBlank @Size(max=160)
                                   @Pattern(regexp="^[A-Za-z0-9][A-Za-z0-9_.-]*$") String runtimeInstanceId,
                                   @NotNull UUID incarnationId,
                                   @NotBlank @Pattern(regexp="sha256:[a-f0-9]{64}") String configDigest) {}
    public record RuntimeRestartPlanRequest(@Min(1) long fencingToken,
                                            @NotBlank @Pattern(regexp="sha256:[a-f0-9]{64}")
                                            String expectedConfigDigest) {}
    public record RuntimeRestartOutcomeRequest(@Min(1) long fencingToken,
                                               @NotBlank @Pattern(regexp="BLOCKED") String outcome) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CreateDeploymentRequest(@NotBlank @Size(max=160) String name,
                                          @NotNull UUID agentVersionId, @NotNull UUID runtimeId,
                                          @NotNull JsonNode configuration,
                                          JsonNode mcpServers) {}
    public record DeploymentResponse(UUID id, String name, UUID activeRevisionId, Instant createdAt) {}
    public record DeploymentCollection(List<DeploymentResponse> items) {}
    public record CreateRunRequest(@NotNull UUID deploymentId,
                                  @NotNull @JsonDeserialize(using = RunInputDeserializer.class) JsonNode input) {}
    public record RunResponse(UUID id, UUID deploymentRevisionId, UUID agentVersionId, UUID runtimeId,
                              String sessionId, String status, JsonNode input, JsonNode result,
                              Instant createdAt, Instant updatedAt,
                              @JsonInclude(JsonInclude.Include.NON_NULL) String keyCallOutcome,
                              @JsonInclude(JsonInclude.Include.NON_NULL) RunKeyCaller keyCaller) {}
    public record RunKeyCaller(UUID invokerId, String invokerSubject) {}
    public record RunCancel(@NotNull Instant requestedAt, @NotBlank @Size(max=500) String reason) {}
    public record RunEvent(@NotNull UUID runId, @NotBlank String sessionId, @Min(0) long cursor,
                           @NotBlank @Size(max=160) String type, @NotNull Instant occurredAt,
                           @NotNull JsonNode payload) {}
    public record RunEventBatch(@NotNull @Size(max=1000) List<@Valid RunEvent> events) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RunResult(@NotNull UUID runId, @NotBlank String sessionId,
                            @NotNull @Pattern(regexp="succeeded|failed|cancelled") String outcome,
                            @NotNull Instant completedAt, @Size(max=10000) String summary,
                            JsonNode output, @NotNull List<JsonNode> artifacts,
                            // Optional per-Run model usage from the contract; absent means
                            // "not metered", which is different from zero.
                            JsonNode usage) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record StudioLink(boolean available, URI url, String sessionId,
                             boolean directNavigation, String reason) {}

    /** host 冷启登记/hydrate 用的 lineage 投影 */
    public record HostLineageRequest(@NotNull UUID hostStateLineageId) {}

    public record HostLineageResponse(@NotNull UUID hostStateLineageId) {}

    /**
     * host 准入回执平台投影写入体（Intent R1）
     *
     * @param receiptCanonical 完整回执 JSON；不可空
     * @param admittedAt 回执 admittedAt；不可空
     */
    public record HostAdmissionReceiptRequest(
            @NotBlank String receiptCanonical,
            @NotNull Instant admittedAt) {}

    /**
     * host 准入回执平台投影读回
     *
     * @param receiptCanonical 平台权威回执 JSON；不可空
     */
    public record HostAdmissionReceiptResponse(@NotBlank String receiptCanonical) {}
}
