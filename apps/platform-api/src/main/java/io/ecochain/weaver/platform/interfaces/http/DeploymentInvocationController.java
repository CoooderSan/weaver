package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.application.ControlPlaneService;
import io.ecochain.weaver.platform.application.invocation.DeploymentInvocationService;
import io.ecochain.weaver.platform.application.invocation.WaitSeconds;
import io.ecochain.weaver.platform.application.security.Authorizer;
import io.ecochain.weaver.platform.domain.repository.RunRepository;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;

/** Deployment 的 invocation-key 绑定与 by-key 创建 Run，含可选短同步等待 */
@RestController
@RequestMapping("/api/v1/deployments")
public class DeploymentInvocationController {
    private final DeploymentInvocationService invocations;
    private final ControlPlaneService runs;
    private final Authorizer authorizer;
    private final InvocationRequestReader requests;
    private final ObjectMapper json;
    private final RunWaitService waits;

    /**
     * @param invocations invocation-key 绑定
     * @param runs        与 UUID 入口共享的 Run 创建
     * @param authorizer  动作鉴权
     * @param requests    严格读 body / Idempotency-Key
     * @param json        Run 投影
     * @param waits       waitSeconds>0 时的非阻塞等待
     */
    public DeploymentInvocationController(DeploymentInvocationService invocations, ControlPlaneService runs,
            Authorizer authorizer, InvocationRequestReader requests, ObjectMapper json, RunWaitService waits) {
        this.invocations = invocations;
        this.runs = runs;
        this.authorizer = authorizer;
        this.requests = requests;
        this.json = json;
        this.waits = waits;
    }

    @GetMapping("/{deploymentId}/invocation-key")
    public DeploymentInvocationService.Binding read(@PathVariable UUID deploymentId) {
        return invocations.read(deploymentId);
    }

    @PutMapping("/{deploymentId}/invocation-key")
    public ResponseEntity<DeploymentInvocationService.Binding> bind(@PathVariable UUID deploymentId, HttpServletRequest request) {
        authorizer.require("update", "deployment", deploymentId.toString());
        var result = invocations.bind(deploymentId, requests.binding(request));
        return ResponseEntity.status(result.created() ? 201 : 200).body(result.binding());
    }

    @PostMapping("/by-key/{invocationKey}/runs")
    public Object createRun(@PathVariable String invocationKey, HttpServletRequest request,
            @RequestParam(name = "waitSeconds", defaultValue = "0") int waitSeconds) {
        authorizer.require("create", "run", "new");
        WaitSeconds wait = WaitSeconds.of(waitSeconds);
        var body = requests.run(request);
        UUID deploymentId = invocations.resolveForRun(invocationKey);
        // Keep the Spring service proxy: one transaction, admission and principal/key namespace.
        var result = runs.createRun(deploymentId, body.input(), body.idempotencyKey());
        return respond(result, wait);
    }

    /**
     * 按等待参数选择立即返回或异步收口
     *
     * @param result createRun 的新建或幂等重放结果
     * @param wait   已校验的等待秒数
     * @return wait=0 时 201/200；已终态 200；否则 DeferredResult，超时 202
     */
    private Object respond(RunRepository.CreationResult result, WaitSeconds wait) {
        ApiDtos.RunResponse snapshot = RunProjection.project(result.run(), runs.getRunResult(result.run().id()), json);
        if (wait.isImmediate()) {
            return ResponseEntity.status(result.created() ? 201 : 200).body(snapshot);
        }
        // 业务要的是结果而不是“刚创建”，所以带等待且已终态时与 GET 一样给 200
        if (result.run().status().isTerminal()) {
            return ResponseEntity.ok(snapshot);
        }
        return waits.await(result.run().id(), wait);
    }
}
