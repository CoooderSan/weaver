package io.ecochain.weaver.platform.application.invocation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.ecochain.weaver.platform.domain.model.RunEvent;
import io.ecochain.weaver.platform.domain.repository.RunCallerEvidenceRepository;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * 把创建时落库的调用方身份合并进同一条 Run 事件链上的 {@code run.started}，
 * 这样查事件不必再去拼审计表。
 *
 * <p>平台证据可含 invokerId / invokerSubject（HTTP 调用方凭证身份）。
 * invocation key 仍只是地址。拒绝的外部调用由平台自写 run.started，同样走本合并。</p>
 */
@Component
public class CallChainEventEnricher {
    static final String RUN_STARTED = "run.started";
    static final String CALLER_FIELD = "caller";

    private final RunCallerEvidenceRepository evidence;
    private final ObjectMapper json;

    /**
     * @param evidence 调用方证据存储；不可空
     * @param json     JSON 合并；不可空
     */
    public CallChainEventEnricher(RunCallerEvidenceRepository evidence, ObjectMapper json) {
        this.evidence = evidence;
        this.json = json;
    }

    /**
     * 若事件为 {@code run.started} 且存在调用方证据，则把平台落库的非密 {@code caller} 写入 payload。
     * 平台证据是权威来源：宿主自带的 {@code caller} 不得挡住或替换平台身份。
     *
     * @param runId Run ID
     * @param event 待写入事件；不可空
     * @return 可能已富化的事件；永不写入密钥字段
     */
    public RunEvent enrich(UUID runId, RunEvent event) {
        if (!RUN_STARTED.equals(event.type())) {
            return event;
        }
        return evidence.find(runId).map(raw -> mergeCaller(event, raw)).orElse(event);
    }

    /**
     * 将平台证据 JSON 写入 payload.caller（覆盖宿主自带值）。
     *
     * @param event        原始 run.started
     * @param evidenceJson 已持久化的非密证据；须为 JSON object
     * @return 带平台 caller 的新事件；证据非法时抛 IllegalStateException
     */
    private RunEvent mergeCaller(RunEvent event, String evidenceJson) {
        try {
            JsonNode payload = json.readTree(event.payloadJson() == null || event.payloadJson().isBlank()
                    ? "{}" : event.payloadJson());
            if (!(payload instanceof ObjectNode object)) {
                return event;
            }
            JsonNode caller = json.readTree(evidenceJson);
            if (!caller.isObject()) {
                return event;
            }
            // 创建时落库的身份优先：宿主 payload 里的 caller 不能静默顶替平台证据
            object.set(CALLER_FIELD, caller);
            return new RunEvent(event.runId(), event.sessionId(), event.cursor(), event.type(),
                    event.occurredAt(), json.writeValueAsString(object));
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("run caller evidence is not valid JSON", failure);
        }
    }
}
