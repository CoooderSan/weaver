package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.application.ControlPlaneService;
import io.ecochain.weaver.platform.application.invocation.DeploymentInvocationService;
import io.ecochain.weaver.platform.application.invocation.HttpDeploymentRunInvocation;
import io.ecochain.weaver.platform.application.invocation.RunCallerEvidenceFactory;
import io.ecochain.weaver.platform.application.invocation.WaitSeconds;
import io.ecochain.weaver.platform.domain.repository.RunRepository;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * 外部调用 Deployment 的最小入口：只凭调用方凭证，不升级为管理主体
 */
@RestController
@RequestMapping("/api/v1/invocations")
public class ExternalInvocationController {
    private final HttpDeploymentRunInvocation invocations;
    private final DeploymentInvocationService keys;
    private final RunCallerEvidenceFactory callerEvidence;
    private final InvocationRequestReader requests;
    private final ControlPlaneService runs;
    private final ObjectMapper json;
    private final RunWaitService waits;

    /**
     * @param invocations    评估并创建/拒绝
     * @param keys           by-key 解析
     * @param callerEvidence 非密快照
     * @param requests       读 body
     * @param runs           Run 投影
     * @param json           JSON
     * @param waits          可选等待
     */
    public ExternalInvocationController(HttpDeploymentRunInvocation invocations, DeploymentInvocationService keys,
            RunCallerEvidenceFactory callerEvidence, InvocationRequestReader requests, ControlPlaneService runs,
            ObjectMapper json, RunWaitService waits) {
        this.invocations = invocations;
        this.keys = keys;
        this.callerEvidence = callerEvidence;
        this.requests = requests;
        this.runs = runs;
        this.json = json;
        this.waits = waits;
    }

    /**
     * 按 Deployment ID 外部调用；缺凭证仍落到 401 链
     *
     * @param deploymentId 目标 Deployment
     * @param request      含可选凭证与 body
     * @param waitSeconds  可选等待秒数，默认 0
     * @return 201/200/202 或拒绝问题详情
     */
    @PostMapping("/by-id/{deploymentId}/runs")
    public Object createById(@PathVariable UUID deploymentId, HttpServletRequest request,
            @RequestParam(name = "waitSeconds", defaultValue = "0") int waitSeconds) {
        var body = requests.run(request);
        var result = invocations.create(request, deploymentId, body.input(), body.idempotencyKey(),
                decision -> callerEvidence.forById(deploymentId, invocations.actorSubject(), decision.invoker()));
        return respond(result, WaitSeconds.of(waitSeconds));
    }

    /**
     * 按 invocation key 外部调用；key 只是地址，鉴权走凭证评估
     *
     * @param invocationKey 绑定地址
     * @param request       含可选凭证与 body
     * @param waitSeconds   可选等待秒数，默认 0
     * @return 201/200/202 或拒绝问题详情
     */
    @PostMapping("/by-key/{invocationKey}/runs")
    public Object createByKey(@PathVariable String invocationKey, HttpServletRequest request,
            @RequestParam(name = "waitSeconds", defaultValue = "0") int waitSeconds) {
        var body = requests.run(request);
        // 外部 by-key 只把 key 当地址；鉴权在凭证评估，避免匿名 403 盖住 401 链
        UUID deploymentId = keys.resolveDeployment(invocationKey);
        var result = invocations.create(request, deploymentId, body.input(), body.idempotencyKey(),
                decision -> callerEvidence.forByKey(deploymentId, invocationKey, invocations.actorSubject(),
                        decision.invoker()));
        return respond(result, WaitSeconds.of(waitSeconds));
    }

    /**
     * 按等待参数选择立即返回或异步收口
     *
     * @param result 创建或重放
     * @param wait   已校验秒数
     * @return 201/200 或 DeferredResult
     */
    private Object respond(RunRepository.CreationResult result, WaitSeconds wait) {
        ApiDtos.RunResponse snapshot = RunProjection.project(result.run(), runs.getRunResult(result.run().id()), json);
        if (wait.isImmediate()) {
            return ResponseEntity.status(result.created() ? 201 : 200).body(snapshot);
        }
        if (result.run().status().isTerminal()) {
            return ResponseEntity.ok(snapshot);
        }
        return waits.await(result.run().id(), wait);
    }
}
