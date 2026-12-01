package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.ecochain.weaver.platform.application.conversation.ConversationClosed;
import io.ecochain.weaver.platform.application.conversation.ConversationCursors;
import io.ecochain.weaver.platform.application.invocation.RunBecameTerminal;
import io.ecochain.weaver.platform.application.invocation.RunEventsCommitted;
import io.ecochain.weaver.platform.domain.model.ConversationStatus;
import io.ecochain.weaver.platform.domain.model.Run;
import io.ecochain.weaver.platform.domain.model.RunEvent;
import io.ecochain.weaver.platform.domain.model.RunStatus;
import io.ecochain.weaver.platform.domain.repository.ConversationRepository;
import io.ecochain.weaver.platform.domain.repository.PlatformRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

/**
 * 业务 SSE 出口：按游标回放已落库事件，再用提交后通知和定时补拉推增量
 */
@Component
public class EventStreamService {
    static final long HEARTBEAT_MILLIS = 15_000L;
    static final long IDLE_MILLIS = 15L * 60L * 1000L;
    static final long EMITTER_TIMEOUT_MILLIS = 30L * 60L * 1000L;
    private static final int CATCH_UP_LIMIT = 500;

    private final ConcurrentHashMap<UUID, CopyOnWriteArrayList<RunStream>> runs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, CopyOnWriteArrayList<ConversationStream>> conversations =
            new ConcurrentHashMap<>();
    private final PlatformRepository platform;
    private final ConversationRepository conversationRepository;
    private final ObjectMapper json;
    private final Clock clock;
    private final Supplier<SseEmitter> emitters;

    /**
     * @param platform               读 Run 事件与终态；心跳线程不走鉴权
     * @param conversationRepository 读会话事件、关闭状态和 run→会话归属
     * @param json                   与 JSON GET 同形的投影
     * @param clock                  空闲超时与心跳
     */
    @Autowired
    public EventStreamService(PlatformRepository platform, ConversationRepository conversationRepository,
                              ObjectMapper json, Clock clock) {
        this(platform, conversationRepository, json, clock, () -> new SseEmitter(EMITTER_TIMEOUT_MILLIS));
    }

    /**
     * 测试可注入 emitter 工厂，避免依赖 Spring 包内非 public 的 Handler
     *
     * @param platform               读 Run 事件与终态
     * @param conversationRepository 读会话事件
     * @param json                   投影
     * @param clock                  时钟
     * @param emitters               创建未完成的 SSE；不可空
     */
    EventStreamService(PlatformRepository platform, ConversationRepository conversationRepository,
                       ObjectMapper json, Clock clock, Supplier<SseEmitter> emitters) {
        this.platform = Objects.requireNonNull(platform, "platform");
        this.conversationRepository = Objects.requireNonNull(conversationRepository, "conversationRepository");
        this.json = Objects.requireNonNull(json, "json");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.emitters = Objects.requireNonNull(emitters, "emitters");
    }

    /**
     * 订阅一次 Run 的事件流；先回放 afterCursor 之后的行
     *
     * @param runId       已鉴权存在的 Run
     * @param afterCursor 已确认的最后 cursor，缺省 -1 表示从头
     * @return 未完成的 SSE；Run 终态冲完后关闭
     */
    public SseEmitter subscribeRun(UUID runId, long afterCursor) {
        SseEmitter emitter = emitters.get();
        RunStream stream = new RunStream(runId, emitter, afterCursor);
        // 先入订阅表再回放：AFTER_COMMIT 通知不会落在回放窗口之外，同订阅靠 flush 锁去重
        runs.computeIfAbsent(runId, ignored -> new CopyOnWriteArrayList<>()).add(stream);
        emitter.onCompletion(() -> removeRun(stream));
        emitter.onTimeout(() -> completeQuietly(emitter));
        emitter.onError(ignored -> removeRun(stream));
        flushRun(stream);
        return emitter;
    }

    /**
     * 订阅一个会话跨 turn 的事件流
     *
     * @param conversationId 已鉴权存在的会话
     * @param afterCursor    不透明 {@code turnSeq:cursor}，可空表示从头
     * @return 未完成的 SSE；会话关闭或空闲超时后关闭
     */
    public SseEmitter subscribeConversation(UUID conversationId, String afterCursor) {
        long[] position = ConversationCursors.parse(afterCursor);
        SseEmitter emitter = emitters.get();
        ConversationStream stream = new ConversationStream(conversationId, emitter, position[0], position[1],
                clock.millis());
        // 与 Run 流相同：先订阅再按游标补拉，避免关流通知与回放竞态漏事件
        conversations.computeIfAbsent(conversationId, ignored -> new CopyOnWriteArrayList<>()).add(stream);
        emitter.onCompletion(() -> removeConversation(stream));
        emitter.onTimeout(() -> completeQuietly(emitter));
        emitter.onError(ignored -> removeConversation(stream));
        flushConversation(stream);
        if (closed(conversationId)) {
            completeQuietly(emitter);
        }
        return emitter;
    }

    /**
     * 解析 Run 的 Last-Event-ID；非法时 400
     *
     * @param lastEventId 可空
     * @param afterCursor query 上的 cursor
     * @return 订阅用的 afterCursor
     */
    public static long resolveRunCursor(String lastEventId, long afterCursor) {
        if (lastEventId == null || lastEventId.isBlank()) {
            return afterCursor;
        }
        try {
            return Long.parseLong(lastEventId.trim());
        } catch (NumberFormatException failure) {
            throw new IllegalArgumentException("Last-Event-ID is not an integer cursor", failure);
        }
    }

    /**
     * 事务提交后按游标补拉该 Run（及所属会话）的新事件
     *
     * @param event 刚插入事件的 Run
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onEventsCommitted(RunEventsCommitted event) {
        flushRunSubscribers(event.runId());
        conversationRepository.findConversationIdByRunId(event.runId())
                .ifPresent(this::flushConversationSubscribers);
    }

    /**
     * Run 终态提交后冲完剩余事件再关 Run 流
     *
     * @param event 已终态的 Run
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onRunTerminal(RunBecameTerminal event) {
        flushRunSubscribers(event.runId());
        CopyOnWriteArrayList<RunStream> subscribers = runs.get(event.runId());
        if (subscribers == null) {
            return;
        }
        for (RunStream stream : subscribers) {
            completeQuietly(stream.emitter);
        }
    }

    /**
     * 会话关闭后结束该会话 SSE；不取消仍在飞的 Run
     *
     * @param event 已关闭的会话
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onConversationClosed(ConversationClosed event) {
        flushConversationSubscribers(event.conversationId());
        CopyOnWriteArrayList<ConversationStream> subscribers = conversations.get(event.conversationId());
        if (subscribers == null) {
            return;
        }
        for (ConversationStream stream : subscribers) {
            completeQuietly(stream.emitter);
        }
    }

    /**
     * 心跳 comment 保活，并按游标补拉以防漏通知。
     * Run 流不因空闲关闭：长推理/工具等待期间可能十几分钟没有 {@code run_event}，只靠终态、emitter 超时或客户端断开结束。
     * 会话流仍在连续无业务事件超过 {@link #IDLE_MILLIS} 后关闭。
     */
    @Scheduled(fixedDelay = HEARTBEAT_MILLIS)
    public void heartbeatAndCatchUp() {
        long now = clock.millis();
        for (CopyOnWriteArrayList<RunStream> subscribers : List.copyOf(runs.values())) {
            for (RunStream stream : subscribers) {
                ping(stream.emitter);
                flushRun(stream);
            }
        }
        for (CopyOnWriteArrayList<ConversationStream> subscribers : List.copyOf(conversations.values())) {
            for (ConversationStream stream : subscribers) {
                if (now - stream.lastActivityMillis > IDLE_MILLIS) {
                    completeQuietly(stream.emitter);
                    continue;
                }
                ping(stream.emitter);
                flushConversation(stream);
                if (closed(stream.conversationId)) {
                    completeQuietly(stream.emitter);
                }
            }
        }
    }

    /**
     * 按当前 lastCursor 把新行写成 SSE 帧；同一订阅串行化，避免心跳与提交后通知重复推送
     *
     * @param stream 一条 Run 订阅
     */
    void flushRun(RunStream stream) {
        // 锁对象在订阅内部，不锁方法参数，避免调用方与心跳抢同一参数引用
        synchronized (stream.lock) {
            List<RunEvent> batch = platform.listEvents(stream.runId, stream.lastCursor);
            for (RunEvent event : batch) {
                if (!send(stream.emitter, String.valueOf(event.cursor()), "run.event", runPayload(event))) {
                    return;
                }
                stream.lastCursor = event.cursor();
            }
            if (terminal(stream.runId)) {
                completeQuietly(stream.emitter);
            }
        }
    }

    /**
     * 按复合游标把会话新事件写成 SSE 帧；同一订阅串行化补拉
     *
     * @param stream 一条会话订阅
     */
    void flushConversation(ConversationStream stream) {
        // 与 Run 流相同：每条订阅自带锁，不把 stream 参数当监视器
        synchronized (stream.lock) {
            List<ConversationRepository.ConversationEvent> batch = conversationRepository.listEvents(
                    stream.conversationId, stream.lastSeq, stream.lastCursor, CATCH_UP_LIMIT);
            for (ConversationRepository.ConversationEvent event : batch) {
                String id = ConversationCursors.format(event.turnSeq(), event.cursor());
                if (!send(stream.emitter, id, "conversation.event", conversationPayload(event))) {
                    return;
                }
                stream.lastSeq = event.turnSeq();
                stream.lastCursor = event.cursor();
                stream.lastActivityMillis = clock.millis();
            }
        }
    }

    private void flushRunSubscribers(UUID runId) {
        CopyOnWriteArrayList<RunStream> subscribers = runs.get(runId);
        if (subscribers == null) {
            return;
        }
        for (RunStream stream : subscribers) {
            flushRun(stream);
        }
    }

    private void flushConversationSubscribers(UUID conversationId) {
        CopyOnWriteArrayList<ConversationStream> subscribers = conversations.get(conversationId);
        if (subscribers == null) {
            return;
        }
        for (ConversationStream stream : subscribers) {
            flushConversation(stream);
        }
    }

    private void removeRun(RunStream stream) {
        runs.computeIfPresent(stream.runId, (ignored, subscribers) -> {
            subscribers.remove(stream);
            return subscribers.isEmpty() ? null : subscribers;
        });
    }

    private void removeConversation(ConversationStream stream) {
        conversations.computeIfPresent(stream.conversationId, (ignored, subscribers) -> {
            subscribers.remove(stream);
            return subscribers.isEmpty() ? null : subscribers;
        });
    }

    private boolean send(SseEmitter emitter, String id, String name, JsonNode data) {
        try {
            emitter.send(SseEmitter.event().id(id).name(name).data(data));
            return true;
        } catch (IOException | IllegalStateException failure) {
            completeQuietly(emitter);
            return false;
        }
    }

    /**
     * 发送不推进游标的 SSE comment 心跳；Spring 会写成 {@code : ping}
     *
     * @param emitter 仍打开的订阅
     */
    private void ping(SseEmitter emitter) {
        try {
            // comment 参数会接在冒号后面；前导空格才能得到契约要求的 `: ping`
            emitter.send(SseEmitter.event().comment(" ping"));
        } catch (IOException | IllegalStateException failure) {
            completeQuietly(emitter);
        }
    }

    private static void completeQuietly(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (IllegalStateException ignored) {
            // 已经完成的 emitter 再 complete 会抛状态异常，订阅表由 onCompletion 摘掉
        }
    }

    private boolean terminal(UUID runId) {
        return platform.findRun(runId).map(Run::status).filter(RunStatus::isTerminal).isPresent();
    }

    private boolean closed(UUID conversationId) {
        return conversationRepository.findById(conversationId)
                .filter(conversation -> conversation.status() == ConversationStatus.CLOSED)
                .isPresent();
    }

    private JsonNode runPayload(RunEvent event) {
        ObjectNode node = json.createObjectNode()
                .put("runId", event.runId().toString())
                .put("sessionId", event.sessionId())
                .put("cursor", event.cursor())
                .put("type", event.type())
                .put("occurredAt", event.occurredAt().toString());
        node.set("payload", payload(event.payloadJson()));
        return node;
    }

    private JsonNode conversationPayload(ConversationRepository.ConversationEvent event) {
        ObjectNode node = json.createObjectNode()
                .put("turnSeq", event.turnSeq())
                .put("runId", event.runId().toString())
                .put("cursor", event.cursor())
                .put("type", event.type())
                .put("occurredAt", event.occurredAt().toString());
        node.set("payload", payload(event.payloadJson()));
        return node;
    }

    private JsonNode payload(String raw) {
        try {
            return json.readTree(raw);
        } catch (JsonProcessingException failure) {
            return json.createObjectNode();
        }
    }

    static final class RunStream {
        private final Object lock = new Object();
        private final UUID runId;
        private final SseEmitter emitter;
        private long lastCursor;

        /**
         * @param runId      订阅的 Run
         * @param emitter    这条连接
         * @param lastCursor 已确认游标，缺省 -1
         */
        private RunStream(UUID runId, SseEmitter emitter, long lastCursor) {
            this.runId = runId;
            this.emitter = emitter;
            this.lastCursor = lastCursor;
        }
    }

    static final class ConversationStream {
        private final Object lock = new Object();
        private final UUID conversationId;
        private final SseEmitter emitter;
        private long lastSeq;
        private long lastCursor;
        private volatile long lastActivityMillis;

        private ConversationStream(UUID conversationId, SseEmitter emitter, long lastSeq, long lastCursor,
                                   long lastActivityMillis) {
            this.conversationId = conversationId;
            this.emitter = emitter;
            this.lastSeq = lastSeq;
            this.lastCursor = lastCursor;
            this.lastActivityMillis = lastActivityMillis;
        }
    }
}
