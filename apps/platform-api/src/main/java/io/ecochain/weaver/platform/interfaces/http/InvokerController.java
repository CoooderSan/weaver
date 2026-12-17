package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.ecochain.weaver.platform.application.invocation.Invoker;
import io.ecochain.weaver.platform.application.invocation.InvokerService;
import io.ecochain.weaver.platform.domain.model.InvokerRunHistory;
import io.ecochain.weaver.platform.application.invocation.InvokerSummary;
import io.ecochain.weaver.platform.application.invocation.IssuedInvokerCredential;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 调用方开通、签发凭证与 Deployment 绑定。响应不含已落库密钥。 */
@RestController
@RequestMapping("/api/v1/invokers")
public class InvokerController {
    private final InvokerService invokers;

    /**
     * @param invokers 调用方应用服务；不可空
     */
    public InvokerController(InvokerService invokers) {
        this.invokers = invokers;
    }

    @GetMapping
    public InvokerCollectionResponse list() {
        return new InvokerCollectionResponse(invokers.list().stream().map(InvokerController::toSummary).toList());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public InvokerResponse create(@Valid @RequestBody CreateInvokerRequest request) {
        return toResponse(invokers.create(request.subject()));
    }

    @GetMapping("/{invokerId}")
    public InvokerResponse get(@PathVariable UUID invokerId) {
        return toResponse(invokers.get(invokerId));
    }

    /**
     * 这把 Key 发起的调用历史。新到旧，无搜索、无分页。响应不含密钥。
     *
     * @param invokerId 调用方
     * @return 时间、目标 Deployment 与三态
     */
    @GetMapping("/{invokerId}/runs")
    public InvokerRunHistoryResponse runs(@PathVariable UUID invokerId) {
        return new InvokerRunHistoryResponse(invokers.listRuns(invokerId).stream()
                .map(InvokerController::toHistory).toList());
    }

    @PutMapping("/{invokerId}")
    public InvokerResponse rename(@PathVariable UUID invokerId, @Valid @RequestBody CreateInvokerRequest request) {
        return toResponse(invokers.rename(invokerId, request.subject()));
    }

    /**
     * 禁用。保留当前凭证哈希、绑定和历史，不取消进行中的 Run。
     *
     * @param invokerId 调用方
     * @return 禁用后的调用方
     */
    @PostMapping("/{invokerId}/disable")
    public InvokerResponse disable(@PathVariable UUID invokerId) {
        return toResponse(invokers.disable(invokerId));
    }

    /**
     * 启用。同一把凭证恢复可用，不重新签发。
     *
     * @param invokerId 调用方
     * @return 启用后的调用方
     */
    @PostMapping("/{invokerId}/enable")
    public InvokerResponse enable(@PathVariable UUID invokerId) {
        return toResponse(invokers.enable(invokerId));
    }

    /**
     * 删除。作废当前凭证、移除绑定，并从列表消失。不取消进行中的 Run。
     *
     * @param invokerId 调用方
     */
    @DeleteMapping("/{invokerId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable UUID invokerId) {
        invokers.delete(invokerId);
    }

    /**
     * 首次签发。已有有效凭证时返回 409。
     *
     * @param invokerId 调用方
     * @return 一次性明文
     */
    @PostMapping("/{invokerId}/credentials")
    @ResponseStatus(HttpStatus.CREATED)
    public IssuedCredentialResponse issue(@PathVariable UUID invokerId) {
        return issued(invokers.issue(invokerId));
    }

    /**
     * 重新生成：作废旧凭证并签发一把新的。明文只在本次响应出现。
     *
     * @param invokerId 调用方
     * @return 一次性明文
     */
    @PostMapping("/{invokerId}/credentials/rotate")
    @ResponseStatus(HttpStatus.CREATED)
    public IssuedCredentialResponse rotate(@PathVariable UUID invokerId) {
        return issued(invokers.rotate(invokerId));
    }

    @PutMapping("/{invokerId}/deployments/{deploymentId}")
    public ResponseEntity<InvokerResponse> bind(@PathVariable UUID invokerId, @PathVariable UUID deploymentId) {
        InvokerService.Binding result = invokers.bind(invokerId, deploymentId);
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(toResponse(result.invoker()));
    }

    @DeleteMapping("/{invokerId}/deployments/{deploymentId}")
    public InvokerResponse unbind(@PathVariable UUID invokerId, @PathVariable UUID deploymentId) {
        return toResponse(invokers.unbind(invokerId, deploymentId));
    }

    /**
     * 投影公开身份和掩码提示。
     *
     * @param invoker 调用方；不可空
     * @return 接口响应
     */
    private static InvokerResponse toResponse(Invoker invoker) {
        return new InvokerResponse(invoker.id(), invoker.subject(), invoker.createdAt(), invoker.deploymentIds(),
                secretHint(invoker.currentSecretLast4()), status(invoker.disabled()));
    }

    private static InvokerSummaryResponse toSummary(InvokerSummary summary) {
        return new InvokerSummaryResponse(summary.id(), summary.subject(), summary.createdAt(),
                summary.boundDeploymentCount(), summary.deploymentIds(), secretHint(summary.currentSecretLast4()),
                status(summary.disabled()));
    }

    private static String status(boolean disabled) {
        return disabled ? "disabled" : "enabled";
    }

    private static String secretHint(String last4) {
        return last4 == null ? null : "wvk_****" + last4;
    }

    private static InvokerRunHistoryItem toHistory(InvokerRunHistory row) {
        return new InvokerRunHistoryItem(row.runId(), row.createdAt(), row.deploymentId(), row.deploymentName(),
                row.runStatus(), row.outcome());
    }

    private static IssuedCredentialResponse issued(IssuedInvokerCredential issued) {
        return new IssuedCredentialResponse(issued.credentialId(), issued.invoker().id(),
                issued.invoker().subject(), issued.secret());
    }

    public record CreateInvokerRequest(
            @NotBlank @Size(max = 128) String subject) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record InvokerResponse(UUID id, String subject, Instant createdAt, List<UUID> deploymentIds,
            String currentSecretHint, String status) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record InvokerSummaryResponse(UUID id, String subject, Instant createdAt, int boundDeploymentCount,
            List<UUID> deploymentIds, String currentSecretHint, String status) {
    }

    public record InvokerCollectionResponse(List<InvokerSummaryResponse> items) {
    }

    public record InvokerRunHistoryItem(UUID runId, Instant createdAt, UUID deploymentId, String deploymentName,
            String runStatus, String outcome) {
    }

    public record InvokerRunHistoryResponse(List<InvokerRunHistoryItem> items) {
    }

    public record IssuedCredentialResponse(UUID credentialId, UUID invokerId, String subject, String secret) {
    }
}
