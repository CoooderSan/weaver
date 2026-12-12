package io.ecochain.weaver.platform.application.invocation;

import java.util.Objects;
import java.util.UUID;

/**
 * 一次 Run 创建时落在调用链上的调用方身份快照。
 *
 * <p>deployment / invocation-key 仍只是地址。HTTP 调用必须带 invoker 凭证对应的非密身份。
 * 不得包含密钥或完整凭据。</p>
 *
 * @param deploymentId    被调用的 Deployment；不可空
 * @param invocationKey   绑定的 invocation key；未绑定时为 null
 * @param actorSubject    创建 Run 时的平台主体；不可空且不含凭据
 * @param entry           入口：{@code by-key} 或 {@code by-id}
 * @param invokerId       调用方凭证对应的身份；会话内部创建可空
 * @param invokerSubject  调用方公开主体；与 invokerId 同时有或同时无
 */
public record RunCallerEvidence(
        UUID deploymentId,
        String invocationKey,
        String actorSubject,
        String entry,
        UUID invokerId,
        String invokerSubject) {

    public static final String SCHEMA_VERSION = "weaver.run-caller.v1";
    public static final String ENTRY_BY_KEY = "by-key";
    public static final String ENTRY_BY_ID = "by-id";

    /**
     * 校验并构造调用方证据
     *
     * @param deploymentId    Deployment ID；不可空
     * @param invocationKey   invocation key；可空
     * @param actorSubject    平台主体；不可空、不可空白、长度 ≤255
     * @param entry           {@link #ENTRY_BY_KEY} 或 {@link #ENTRY_BY_ID}
     * @param invokerId       调用方 ID；可空
     * @param invokerSubject  调用方主体；与 invokerId 成对
     */
    public RunCallerEvidence {
        Objects.requireNonNull(deploymentId, "deploymentId");
        if (actorSubject == null || actorSubject.isBlank() || actorSubject.length() > 255
                || actorSubject.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("actorSubject is not a bounded printable subject");
        }
        if (!ENTRY_BY_KEY.equals(entry) && !ENTRY_BY_ID.equals(entry)) {
            throw new IllegalArgumentException("entry must be by-key or by-id");
        }
        if (invocationKey != null) {
            InvocationKey.requireValid(invocationKey);
        }
        if (ENTRY_BY_KEY.equals(entry) && invocationKey == null) {
            throw new IllegalArgumentException("by-key entry requires invocationKey");
        }
        if ((invokerId == null) != (invokerSubject == null)) {
            throw new IllegalArgumentException("invokerId and invokerSubject must both be present or both absent");
        }
        if (invokerSubject != null) {
            InvokerSubjects.requireValid(invokerSubject);
        }
    }

    /**
     * UUID 入口创建：invocation key 可为已绑定值或 null
     *
     * @param deploymentId   Deployment ID
     * @param invocationKey  已绑定 key；可空
     * @param actorSubject   平台主体
     * @return 证据
     */
    public static RunCallerEvidence byId(UUID deploymentId, String invocationKey, String actorSubject) {
        return byId(deploymentId, invocationKey, actorSubject, null);
    }

    /**
     * UUID 入口并带调用方凭证身份
     *
     * @param deploymentId   Deployment ID
     * @param invocationKey  已绑定 key；可空
     * @param actorSubject   平台主体
     * @param invoker        调用方；可空
     * @return 证据
     */
    public static RunCallerEvidence byId(UUID deploymentId, String invocationKey, String actorSubject, Invoker invoker) {
        return new RunCallerEvidence(deploymentId, invocationKey, actorSubject, ENTRY_BY_ID,
                invoker == null ? null : invoker.id(),
                invoker == null ? null : invoker.subject());
    }

    /**
     * by-key 入口创建：key 必须有效
     *
     * @param deploymentId   解析出的 Deployment ID
     * @param invocationKey  路径上的 key
     * @param actorSubject   平台主体
     * @return 证据
     */
    public static RunCallerEvidence byKey(UUID deploymentId, String invocationKey, String actorSubject) {
        return byKey(deploymentId, invocationKey, actorSubject, null);
    }

    /**
     * by-key 入口并带调用方凭证身份
     *
     * @param deploymentId   解析出的 Deployment ID
     * @param invocationKey  路径上的 key
     * @param actorSubject   平台主体
     * @param invoker        调用方；可空
     * @return 证据
     */
    public static RunCallerEvidence byKey(UUID deploymentId, String invocationKey, String actorSubject, Invoker invoker) {
        return new RunCallerEvidence(deploymentId, invocationKey, actorSubject, ENTRY_BY_KEY,
                invoker == null ? null : invoker.id(),
                invoker == null ? null : invoker.subject());
    }
}
