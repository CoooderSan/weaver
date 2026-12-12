package io.ecochain.weaver.platform.interfaces.http;

import io.ecochain.weaver.platform.application.invocation.Invoker;
import io.ecochain.weaver.platform.application.invocation.InvokerService;
import io.ecochain.weaver.platform.application.invocation.IssuedInvokerCredential;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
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

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public InvokerResponse create(@Valid @RequestBody CreateInvokerRequest request) {
        return toResponse(invokers.create(request.subject()));
    }

    @GetMapping("/{invokerId}")
    public InvokerResponse get(@PathVariable UUID invokerId) {
        return toResponse(invokers.get(invokerId));
    }

    @PostMapping("/{invokerId}/credentials")
    @ResponseStatus(HttpStatus.CREATED)
    public IssuedCredentialResponse issue(@PathVariable UUID invokerId) {
        IssuedInvokerCredential issued = invokers.issue(invokerId);
        return new IssuedCredentialResponse(issued.credentialId(), issued.invoker().id(),
                issued.invoker().subject(), issued.secret());
    }

    @PutMapping("/{invokerId}/deployments/{deploymentId}")
    public ResponseEntity<InvokerResponse> bind(@PathVariable UUID invokerId, @PathVariable UUID deploymentId) {
        InvokerService.Binding result = invokers.bind(invokerId, deploymentId);
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(toResponse(result.invoker()));
    }

    /**
     * 投影公开身份。不得带密钥或哈希。
     *
     * @param invoker 调用方；不可空
     * @return 接口响应
     */
    private static InvokerResponse toResponse(Invoker invoker) {
        return new InvokerResponse(invoker.id(), invoker.subject(), invoker.createdAt(), invoker.deploymentIds());
    }

    public record CreateInvokerRequest(
            @NotBlank @Size(max = 128) String subject) {
    }

    public record InvokerResponse(UUID id, String subject, Instant createdAt, List<UUID> deploymentIds) {
    }

    public record IssuedCredentialResponse(UUID credentialId, UUID invokerId, String subject, String secret) {
    }
}
