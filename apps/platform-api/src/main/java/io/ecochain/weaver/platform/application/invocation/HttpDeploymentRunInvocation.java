package io.ecochain.weaver.platform.application.invocation;

import com.fasterxml.jackson.databind.JsonNode;
import io.ecochain.weaver.platform.application.ControlPlaneService;
import io.ecochain.weaver.platform.application.security.IdentityProvider;
import io.ecochain.weaver.platform.domain.model.Run;
import io.ecochain.weaver.platform.domain.repository.RunRepository;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.function.Function;

/**
 * 外部调用 Deployment 的共用入口：评估凭证、拒绝落链或按已验证调用方创建 Run
 */
@Component
public class HttpDeploymentRunInvocation {
    static final String ANONYMOUS_ACTOR = "invoker:anonymous";

    private final InvokerInvocationGuard guard;
    private final ControlPlaneService runs;
    private final IdentityProvider identities;

    /**
     * @param guard      凭证门禁；不可空
     * @param runs       控制面；不可空
     * @param identities 当前主体；不可空
     */
    public HttpDeploymentRunInvocation(InvokerInvocationGuard guard, ControlPlaneService runs,
            IdentityProvider identities) {
        this.guard = guard;
        this.runs = runs;
        this.identities = identities;
    }

    /**
     * 匿名拒绝时的平台主体占位，不得用客户端声称的身份
     *
     * @return 非密主体
     */
    public String actorSubject() {
        try {
            return identities.currentIdentity().subject();
        } catch (AccessDeniedException missing) {
            return ANONYMOUS_ACTOR;
        }
    }

    /**
     * 评估后创建或拒绝落链
     *
     * @param request        HTTP 请求；不可空
     * @param deploymentId   目标 Deployment
     * @param input          请求 input
     * @param idempotencyKey 幂等键
     * @param evidence       由决定构造非密快照
     * @return 允许时的创建/重放结果
     */
    public RunRepository.CreationResult create(HttpServletRequest request, UUID deploymentId, JsonNode input,
            String idempotencyKey, Function<InvocationAuthDecision, RunCallerEvidence> evidence) {
        InvocationAuthDecision decision = guard.evaluate(request, deploymentId);
        RunCallerEvidence caller = evidence.apply(decision);
        if (!decision.allowed()) {
            Run denied = runs.recordDeniedInvocation(deploymentId, input, idempotencyKey, caller, decision);
            throw new InvokerAccessException(decision.status(), decision.clientMessage(), denied.id());
        }
        return runs.createRun(deploymentId, input, idempotencyKey, caller, decision);
    }
}
