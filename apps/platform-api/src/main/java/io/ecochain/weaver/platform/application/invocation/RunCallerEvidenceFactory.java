package io.ecochain.weaver.platform.application.invocation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * 将 {@link RunCallerEvidence} 序列化为可落库、可进事件的非密 JSON
 */
@Component
public class RunCallerEvidenceFactory {
    private final InvocationKeyBindings bindings;
    private final ObjectMapper json;

    /**
     * @param bindings invocation key 查询；不可空
     * @param json     序列化；不可空
     */
    public RunCallerEvidenceFactory(InvocationKeyBindings bindings, ObjectMapper json) {
        this.bindings = bindings;
        this.json = json;
    }

    /**
     * 为 by-id 创建构造证据：补上当时已绑定的 invocation key（可空）
     *
     * @param deploymentId Deployment ID
     * @param actorSubject 平台主体
     * @return 证据
     */
    public RunCallerEvidence forById(UUID deploymentId, String actorSubject) {
        return forById(deploymentId, actorSubject, null);
    }

    /**
     * UUID 入口并写入调用方凭证身份
     *
     * @param deploymentId Deployment ID
     * @param actorSubject 平台主体
     * @param invoker      HTTP 调用方；可空（会话内部创建）
     * @return 证据
     */
    public RunCallerEvidence forById(UUID deploymentId, String actorSubject, Invoker invoker) {
        return RunCallerEvidence.byId(deploymentId, bindings.findKey(deploymentId), actorSubject, invoker);
    }

    /**
     * 为 by-key 创建构造证据
     *
     * @param deploymentId   解析出的 Deployment
     * @param invocationKey  路径 key
     * @param actorSubject   平台主体
     * @return 证据
     */
    public RunCallerEvidence forByKey(UUID deploymentId, String invocationKey, String actorSubject) {
        return forByKey(deploymentId, invocationKey, actorSubject, null);
    }

    /**
     * by-key 入口并写入调用方凭证身份
     *
     * @param deploymentId  解析出的 Deployment
     * @param invocationKey 路径 key
     * @param actorSubject  平台主体
     * @param invoker       HTTP 调用方；可空
     * @return 证据
     */
    public RunCallerEvidence forByKey(UUID deploymentId, String invocationKey, String actorSubject, Invoker invoker) {
        return RunCallerEvidence.byKey(deploymentId, invocationKey, actorSubject, invoker);
    }

    /**
     * 序列化为事件/表存储用的非密 JSON（含 schemaVersion）
     *
     * @param evidence 证据；不可空
     * @return JSON 对象文本
     */
    public String toJson(RunCallerEvidence evidence) {
        return toJson(evidence, null);
    }

    /**
     * 序列化调用方身份，并在有授权决定时写入非密 authorization 快照
     *
     * @param evidence 证据；不可空
     * @param decision 当时授权判断；可空表示内部/会话创建
     * @return JSON 对象文本
     */
    public String toJson(RunCallerEvidence evidence, InvocationAuthDecision decision) {
        ObjectNode node = json.createObjectNode();
        node.put("schemaVersion", RunCallerEvidence.SCHEMA_VERSION);
        node.put("deploymentId", evidence.deploymentId().toString());
        if (evidence.invocationKey() == null) {
            node.putNull("invocationKey");
        } else {
            node.put("invocationKey", evidence.invocationKey());
        }
        node.put("actorSubject", evidence.actorSubject());
        node.put("entry", evidence.entry());
        if (evidence.invokerId() == null) {
            node.putNull("invokerId");
            node.putNull("invokerSubject");
        } else {
            node.put("invokerId", evidence.invokerId().toString());
            node.put("invokerSubject", evidence.invokerSubject());
        }
        if (decision != null) {
            ObjectNode authorization = node.putObject("authorization");
            authorization.put("schemaVersion", "weaver.invocation-authorization-scope.v1");
            authorization.put("decision", decision.allowed() ? "allow" : "deny");
            authorization.put("reason", decision.reason());
            authorization.put("targetDeploymentId", evidence.deploymentId().toString());
            var bound = authorization.putArray("boundDeploymentIds");
            if (decision.invoker() != null) {
                for (UUID deploymentId : decision.invoker().deploymentIds()) {
                    bound.add(deploymentId.toString());
                }
            }
        }
        try {
            return json.writeValueAsString(node);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("failed to serialize run caller evidence", failure);
        }
    }
}
