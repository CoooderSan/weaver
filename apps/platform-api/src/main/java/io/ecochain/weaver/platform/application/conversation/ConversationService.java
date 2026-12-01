package io.ecochain.weaver.platform.application.conversation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.ecochain.weaver.platform.application.ControlPlaneService;
import io.ecochain.weaver.platform.application.pool.PoolReclaimService;
import io.ecochain.weaver.platform.application.publication.WeaverCanonicalJson;
import io.ecochain.weaver.platform.application.security.Authorizer;
import io.ecochain.weaver.platform.application.security.IdentityProvider;
import io.ecochain.weaver.platform.domain.model.Conversation;
import io.ecochain.weaver.platform.domain.model.ConversationStatus;
import io.ecochain.weaver.platform.domain.model.ConversationTurn;
import io.ecochain.weaver.platform.domain.model.DeploymentRevision;
import io.ecochain.weaver.platform.domain.repository.ConversationPoolStateRepository;
import io.ecochain.weaver.platform.domain.repository.ConversationRepository;
import io.ecochain.weaver.platform.domain.repository.PlatformRepository;
import io.ecochain.weaver.platform.domain.repository.RuntimePoolWorkloadRepository;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Platform-managed conversation control plane.
 *
 * <p>A conversation freezes the deployment revision at creation. Each turn is
 * admitted against exactly one Run, and submissions for the same conversation
 * are serialized by the conversation row lock plus an active-turn check. The
 * turn state is always projected from its Run, never stored twice.</p>
 *
 * <p>TC-01：创建时可带 {@code idleTtlSeconds} invoke 覆盖，投影含生效 TTL 与来源，供回收扫描审计。</p>
 */
@Service
public class ConversationService {
    static final int MAX_KEY_LENGTH = 255;
    private static final String RESOURCE_CONVERSATION = "conversation";
    private static final String FIELD_DEPLOYMENT_ID = "deploymentId";
    private static final String FIELD_IDLE_TTL_SECONDS = "idleTtlSeconds";
    private static final String FIELD_IDLE_TTL_SOURCE = "idleTtlSource";
    static final int EVENT_PAGE_SIZE = 500;

    private final ConversationRepository conversations;
    private final PlatformRepository platform;
    private final ControlPlaneService controlPlane;
    private final PoolReclaimService poolReclaim;
    private final ConversationPoolStateRepository poolStates;
    private final RuntimePoolWorkloadRepository workloads;
    private final Authorizer authorizer;
    private final IdentityProvider identities;
    private final ObjectMapper json;
    private final Clock clock;
    private final Supplier<UUID> ids;
    private final TransactionTemplate turnWrites;
    private final ApplicationEventPublisher events;

    /**
     * @param conversations 会话仓储；不可空
     * @param platform 平台仓储；不可空
     * @param controlPlane 控制面；不可空
     * @param poolReclaim 池回收；不可空
     * @param poolStates 会话池旁表；不可空
     * @param workloads 池工作负载；不可空
     * @param authorizer 鉴权；不可空
     * @param identities 身份；不可空
     * @param json JSON；不可空
     * @param clock 时钟；不可空
     * @param ids UUID 供应；不可空
     * @param transactions 事务管理器；不可空
     * @param events 关闭会话后通知 SSE；不可空
     */
    public ConversationService(ConversationRepository conversations,
                               PlatformRepository platform,
                               ControlPlaneService controlPlane,
                               PoolReclaimService poolReclaim,
                               ConversationPoolStateRepository poolStates,
                               RuntimePoolWorkloadRepository workloads,
                               Authorizer authorizer,
                               IdentityProvider identities,
                               ObjectMapper json,
                               Clock clock,
                               Supplier<UUID> ids,
                               PlatformTransactionManager transactions,
                               ApplicationEventPublisher events) {
        this.conversations = conversations;
        this.platform = platform;
        this.controlPlane = controlPlane;
        this.poolReclaim = poolReclaim;
        this.poolStates = poolStates;
        this.workloads = workloads;
        this.authorizer = authorizer;
        this.identities = identities;
        this.json = json;
        this.clock = clock;
        this.ids = ids;
        this.turnWrites = new TransactionTemplate(Objects.requireNonNull(transactions, "transactions"));
        this.events = Objects.requireNonNull(events, "events");
    }

    /**
     * 创建会话并冻结 active revision；可选 idleTtlSeconds 作为 invoke 覆盖（TC-01）
     *
     * @param body 请求 JSON，须含 deploymentId，可选 idleTtlSeconds；不可空
     * @param idempotencyKey 幂等键；非空且 ≤255
     * @return 会话投影（含生效 idleTtlSeconds / idleTtlSource）
     */
    @Transactional
    public JsonNode create(String body, String idempotencyKey) {
        authorizer.require("create", RESOURCE_CONVERSATION, "new");
        String key = key(idempotencyKey);
        JsonNode request = parse(body);
        UUID deploymentId = id(request.path(FIELD_DEPLOYMENT_ID));
        Integer idleOverride = optionalIdleTtlSeconds(request);
        DeploymentRevision revision = platform.findActiveRevision(deploymentId)
                .orElseThrow(() -> new ConversationException(ConversationException.Kind.NOT_FOUND,
                        "deployment has no active revision"));
        // 幂等摘要含 idle TTL，避免同 key 不同覆盖值被静默重放
        ObjectNode hashBody = json.createObjectNode().put(FIELD_DEPLOYMENT_ID, deploymentId.toString());
        if (idleOverride != null) {
            hashBody.put(FIELD_IDLE_TTL_SECONDS, idleOverride);
        }
        String requestHash = hash(hashBody);
        String principal = identities.currentIdentity().subject();
        Instant now = Instant.now(clock);
        ConversationRepository.CreateResult result = conversations.createIfAbsent(
                new ConversationRepository.NewConversation(ids.get(), deploymentId, revision.id(),
                        revision.agentVersionId(), revision.runtimeId(), principal, key, requestHash, now));
        if (!result.created() && !result.requestHash().equals(requestHash)) {
            throw new ConversationException(ConversationException.Kind.IDEMPOTENCY_CONFLICT);
        }
        // 仅首次创建写入覆盖；重放沿用已落库值（hash 已对齐）
        if (result.created() && idleOverride != null) {
            poolStates.setIdleTtlSeconds(result.conversation().id(), idleOverride, now);
        }
        return project(result.conversation());
    }

    /**
     * 提交一轮 turn；冷池再调时先在事务外拉起温池，再短事务建 turn（B1）
     *
     * @param conversationId 会话 ID；不可空
     * @param body 请求 JSON，须含 input；不可空
     * @param idempotencyKey 幂等键；非空且 ≤255
     * @return turn 投影
     */
    public JsonNode submitTurn(UUID conversationId, String body, String idempotencyKey) {
        authorizer.require("create", "conversation-turn", conversationId.toString());
        String key = key(idempotencyKey);
        JsonNode input = requireInput(parse(body));
        String requestHash = hash(json.createObjectNode()
                .put("conversationId", conversationId.toString())
                .set("input", input));
        // 只读预检：拿 runtimeId 做 warm；不持 FOR UPDATE，避免 K8s 等待握持行锁/连接
        Conversation preview = conversations.findById(conversationId)
                .orElseThrow(() -> new ConversationException(ConversationException.Kind.NOT_FOUND));
        if (!preview.status().acceptsNewTurns()) {
            throw new ConversationException(ConversationException.Kind.CLOSED);
        }
        // B1：ensureWarm 必须在写事务外（ready-timeout 可达约 120s）
        poolReclaim.ensureWarmForConversation(preview.runtimeId(), conversationId);
        return turnWrites.execute(status -> admitTurnAfterWarm(conversationId, key, requestHash, input));
    }

    /**
     * 温池就绪后的短事务：行锁串行 + 幂等/忙检查 + 落 turn
     *
     * @param conversationId 会话 ID；不可空
     * @param key 幂等键；不可空
     * @param requestHash 请求摘要；不可空
     * @param input turn 输入；不可空
     * @return turn 投影
     */
    private JsonNode admitTurnAfterWarm(UUID conversationId, String key, String requestHash, JsonNode input) {
        Conversation conversation = conversations.lockById(conversationId)
                .orElseThrow(() -> new ConversationException(ConversationException.Kind.NOT_FOUND));
        if (!conversation.status().acceptsNewTurns()) {
            throw new ConversationException(ConversationException.Kind.CLOSED);
        }
        ConversationRepository.TurnLookup replay = conversations.findTurnByRequest(conversationId, key).orElse(null);
        if (replay != null) {
            if (!replay.requestHash().equals(requestHash)) {
                throw new ConversationException(ConversationException.Kind.IDEMPOTENCY_CONFLICT);
            }
            return project(replay.turn());
        }
        if (conversations.hasActiveTurn(conversationId)) {
            throw new ConversationException(ConversationException.Kind.BUSY);
        }
        long seq = conversations.nextTurnSeq(conversationId);
        Instant now = Instant.now(clock);
        var created = controlPlane.createRun(conversation.deploymentId(), input,
                "conversation:" + conversationId + ":" + key);
        conversations.bindRunConversation(created.run().id(), conversationId, seq);
        ConversationTurn turn = conversations.insertTurn(ids.get(), conversationId, seq, created.run().id(),
                key, requestHash, now);
        conversations.touch(conversationId, ConversationStatus.ACTIVE, now);
        return project(turn);
    }

    /**
     * 读取会话投影（含生效 idle TTL）
     *
     * @param conversationId 会话；不可空
     * @return 投影
     */
    @Transactional(readOnly = true)
    public JsonNode get(UUID conversationId) {
        authorizer.require("read", RESOURCE_CONVERSATION, conversationId.toString());
        return project(conversations.findById(conversationId)
                .orElseThrow(() -> new ConversationException(ConversationException.Kind.NOT_FOUND)));
    }

    @Transactional(readOnly = true)
    public JsonNode turns(UUID conversationId) {
        authorizer.require("read", RESOURCE_CONVERSATION, conversationId.toString());
        conversations.findById(conversationId)
                .orElseThrow(() -> new ConversationException(ConversationException.Kind.NOT_FOUND));
        List<ConversationTurn> turns = conversations.listTurns(conversationId);
        ObjectNode body = json.createObjectNode();
        ArrayNode items = body.putArray("items");
        for (ConversationTurn turn : turns) {
            items.add(project(turn));
        }
        return body;
    }

    @Transactional(readOnly = true)
    public JsonNode events(UUID conversationId, String afterCursor) {
        authorizer.require("read", RESOURCE_CONVERSATION, conversationId.toString());
        long[] position = ConversationCursors.parse(afterCursor);
        conversations.findById(conversationId)
                .orElseThrow(() -> new ConversationException(ConversationException.Kind.NOT_FOUND));
        List<ConversationRepository.ConversationEvent> events =
                conversations.listEvents(conversationId, position[0], position[1], EVENT_PAGE_SIZE);
        ObjectNode body = json.createObjectNode();
        ArrayNode items = body.putArray("items");
        for (ConversationRepository.ConversationEvent event : events) {
            ObjectNode item = items.addObject()
                    .put("turnSeq", event.turnSeq())
                    .put("runId", event.runId().toString())
                    .put("cursor", event.cursor())
                    .put("type", event.type())
                    .put("occurredAt", event.occurredAt().toString());
            try {
                item.set("payload", json.readTree(event.payloadJson()));
            } catch (com.fasterxml.jackson.core.JacksonException invalid) {
                item.putObject("payload");
            }
        }
        if (events.size() == EVENT_PAGE_SIZE) {
            ConversationRepository.ConversationEvent last = events.get(events.size() - 1);
            body.put("nextCursor", ConversationCursors.format(last.turnSeq(), last.cursor()));
        } else {
            body.putNull("nextCursor");
        }
        return body;
    }

    /**
     * 关闭会话；已关闭则幂等返回。提交后发布 {@link ConversationClosed} 以结束该会话 SSE。
     *
     * @param conversationId 会话 ID；不可空
     * @return 关闭后的投影
     */
    @Transactional
    public JsonNode close(UUID conversationId) {
        authorizer.require("update", RESOURCE_CONVERSATION, conversationId.toString());
        Conversation conversation = conversations.lockById(conversationId)
                .orElseThrow(() -> new ConversationException(ConversationException.Kind.NOT_FOUND));
        if (conversation.status() == ConversationStatus.CLOSED) {
            return project(conversation);
        }
        Instant now = Instant.now(clock);
        conversations.touch(conversationId, ConversationStatus.CLOSED, now);
        events.publishEvent(new ConversationClosed(conversationId));
        return project(new Conversation(conversation.id(), conversation.deploymentId(),
                conversation.deploymentRevisionId(), conversation.agentVersionId(), conversation.runtimeId(),
                ConversationStatus.CLOSED, conversation.createdAt(), now));
    }

    /**
     * 会话投影：基础字段 + 可审计生效 idle TTL
     *
     * @param conversation 会话；不可空
     * @return JSON 投影
     */
    private ObjectNode project(Conversation conversation) {
        IdleTtlResolver.Effective idle = IdleTtlResolver.resolve(
                conversation.id(), conversation.runtimeId(), poolStates, workloads);
        return json.createObjectNode()
                .put("id", conversation.id().toString())
                .put(FIELD_DEPLOYMENT_ID, conversation.deploymentId().toString())
                .put("deploymentRevisionId", conversation.deploymentRevisionId().toString())
                .put("agentVersionId", conversation.agentVersionId().toString())
                .put("runtimeId", conversation.runtimeId().toString())
                .put("status", conversation.status().name())
                .put("createdAt", conversation.createdAt().toString())
                .put("lastActiveAt", conversation.lastActiveAt().toString())
                .put(FIELD_IDLE_TTL_SECONDS, idle.seconds())
                .put(FIELD_IDLE_TTL_SOURCE, idle.source().name());
    }

    private ObjectNode project(ConversationTurn turn) {
        return json.createObjectNode()
                .put("id", turn.id().toString())
                .put("conversationId", turn.conversationId().toString())
                .put("seq", turn.seq())
                .put("runId", turn.runId().toString())
                .put("requestId", turn.requestId())
                .put("state", turn.state().name())
                .put("createdAt", turn.createdAt().toString());
    }

    /**
     * 解析可选 idleTtlSeconds；缺省返回 null，非法类型/越界抛 INVALID_REQUEST
     *
     * @param request 请求体；不可空
     * @return 覆盖秒数或 null
     */
    private Integer optionalIdleTtlSeconds(JsonNode request) {
        JsonNode node = request.get(FIELD_IDLE_TTL_SECONDS);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isIntegralNumber()) {
            throw invalid();
        }
        try {
            return IdleTtlResolver.requireValidOverride(node.asInt());
        } catch (IllegalArgumentException failure) {
            throw invalid();
        }
    }

    private JsonNode parse(String body) {
        if (body == null || body.isBlank() || body.length() > WeaverCanonicalJson.MAX_BYTES) throw invalid();
        try {
            JsonNode parsed = json.readTree(body);
            if (parsed == null || !parsed.isObject()) throw invalid();
            return parsed;
        } catch (com.fasterxml.jackson.core.JacksonException failure) {
            throw invalid();
        }
    }

    private static JsonNode requireInput(JsonNode body) {
        JsonNode input = body.get("input");
        if (input == null || input.isNull()) throw invalid();
        return input;
    }

    private static UUID id(JsonNode value) {
        if (value == null || !value.isTextual()) throw invalid();
        try {
            return UUID.fromString(value.asText());
        } catch (IllegalArgumentException failure) {
            throw invalid();
        }
    }

    private static String key(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > MAX_KEY_LENGTH) {
            throw invalid();
        }
        return idempotencyKey;
    }

    private static String hash(JsonNode value) {
        return WeaverCanonicalJson.digest(value);
    }

    private static ConversationException invalid() {
        return new ConversationException(ConversationException.Kind.INVALID_REQUEST);
    }
}
