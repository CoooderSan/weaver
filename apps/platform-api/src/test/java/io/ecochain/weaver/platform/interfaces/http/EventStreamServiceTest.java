package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.application.conversation.ConversationClosed;
import io.ecochain.weaver.platform.application.conversation.ConversationException;
import io.ecochain.weaver.platform.application.invocation.RunBecameTerminal;
import io.ecochain.weaver.platform.application.invocation.RunEventsCommitted;
import io.ecochain.weaver.platform.domain.model.Conversation;
import io.ecochain.weaver.platform.domain.model.ConversationStatus;
import io.ecochain.weaver.platform.domain.model.Run;
import io.ecochain.weaver.platform.domain.model.RunEvent;
import io.ecochain.weaver.platform.domain.model.RunStatus;
import io.ecochain.weaver.platform.domain.repository.ConversationRepository;
import io.ecochain.weaver.platform.domain.repository.PlatformRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/** 回放、增量补拉、终态关流与非法 Last-Event-ID */
@ExtendWith(MockitoExtension.class)
class EventStreamServiceTest {
    private static final Instant NOW = Instant.parse("2026-11-09T12:00:00Z");
    private final ObjectMapper json = new ObjectMapper();
    @Mock PlatformRepository platform;
    @Mock ConversationRepository conversations;

    @Test
    void runStreamReplaysThenPushesIncrementalAndClosesOnTerminal() {
        UUID runId = UUID.randomUUID();
        when(platform.listEvents(runId, -1)).thenReturn(List.of(event(runId, 0, "run.started")));
        when(platform.findRun(runId)).thenReturn(Optional.of(run(runId, RunStatus.RUNNING)));
        RecordingEmitter emitter = new RecordingEmitter();
        EventStreamService streams = service(() -> emitter);
        streams.subscribeRun(runId, -1);

        assertThat(emitter.payloads).extracting(node -> node.get("cursor").asLong()).containsExactly(0L);

        when(platform.listEvents(runId, 0)).thenReturn(List.of(event(runId, 1, "tool.completed")));
        streams.onEventsCommitted(new RunEventsCommitted(runId));
        assertThat(emitter.payloads).extracting(node -> node.get("type").asText())
                .containsExactly("run.started", "tool.completed");

        when(platform.listEvents(runId, 1)).thenReturn(List.of());
        when(platform.findRun(runId)).thenReturn(Optional.of(run(runId, RunStatus.SUCCEEDED)));
        streams.onRunTerminal(new RunBecameTerminal(runId));
        assertThat(emitter.completed).isTrue();
    }

    @Test
    void conversationStreamReplaysCompositeCursorAndClosesWhenClosed() {
        UUID conversationId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        ConversationRepository.ConversationEvent first = new ConversationRepository.ConversationEvent(
                1, runId, 0, "run.started", NOW, "{}");
        when(conversations.listEvents(conversationId, 0, -1, 500)).thenReturn(List.of(first));
        when(conversations.findById(conversationId)).thenReturn(Optional.of(conversation(conversationId, ConversationStatus.ACTIVE)));
        when(conversations.findConversationIdByRunId(runId)).thenReturn(Optional.of(conversationId));
        RecordingEmitter emitter = new RecordingEmitter();
        EventStreamService streams = service(() -> emitter);
        streams.subscribeConversation(conversationId, null);
        assertThat(emitter.ids).containsExactly("1:0");

        when(conversations.listEvents(conversationId, 1, 0, 500)).thenReturn(List.of(
                new ConversationRepository.ConversationEvent(1, runId, 1, "run.completed", NOW, "{}")));
        streams.onEventsCommitted(new RunEventsCommitted(runId));
        assertThat(emitter.ids).containsExactly("1:0", "1:1");

        streams.onConversationClosed(new ConversationClosed(conversationId));
        assertThat(emitter.completed).isTrue();
    }

    @Test
    void runStreamReconnectsFromCursorAndHeartbeatCatchesUp() {
        UUID runId = UUID.randomUUID();
        when(platform.listEvents(runId, 0)).thenReturn(List.of(event(runId, 1, "tool.completed")));
        when(platform.findRun(runId)).thenReturn(Optional.of(run(runId, RunStatus.RUNNING)));
        RecordingEmitter emitter = new RecordingEmitter();
        EventStreamService streams = service(() -> emitter);
        streams.subscribeRun(runId, 0);
        assertThat(emitter.payloads).extracting(node -> node.get("cursor").asLong()).containsExactly(1L);

        when(platform.listEvents(runId, 1)).thenReturn(List.of(event(runId, 2, "run.completed")));
        streams.heartbeatAndCatchUp();
        assertThat(emitter.payloads).extracting(node -> node.get("type").asText())
                .containsExactly("tool.completed", "run.completed");
        assertThat(emitter.comments).contains(": ping");
    }

    /**
     * Run 流空闲超过 15 分钟仍保持打开；会话流才按无业务事件超时关闭
     */
    @Test
    void runStreamDoesNotCloseOnIdleWhileConversationStreamDoes() {
        AtomicReference<Instant> now = new AtomicReference<>(NOW);
        Clock clock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };
        UUID runId = UUID.randomUUID();
        UUID conversationId = UUID.randomUUID();
        when(platform.listEvents(runId, -1)).thenReturn(List.of());
        when(platform.findRun(runId)).thenReturn(Optional.of(run(runId, RunStatus.RUNNING)));
        when(conversations.listEvents(conversationId, 0, -1, 500)).thenReturn(List.of());
        when(conversations.findById(conversationId)).thenReturn(Optional.of(
                conversation(conversationId, ConversationStatus.ACTIVE)));

        RecordingEmitter runEmitter = new RecordingEmitter();
        RecordingEmitter conversationEmitter = new RecordingEmitter();
        ArrayDeque<SseEmitter> emitters = new ArrayDeque<>();
        emitters.add(runEmitter);
        emitters.add(conversationEmitter);
        EventStreamService streams = new EventStreamService(platform, conversations, json, clock, emitters::removeFirst);

        streams.subscribeRun(runId, -1);
        streams.subscribeConversation(conversationId, null);

        now.set(NOW.plus(Duration.ofMinutes(16)));
        streams.heartbeatAndCatchUp();

        assertThat(runEmitter.completed).isFalse();
        assertThat(runEmitter.comments).contains(": ping");
        assertThat(conversationEmitter.completed).isTrue();
    }

    @Test
    void concurrentCatchUpDoesNotDuplicateFrames() throws Exception {
        UUID runId = UUID.randomUUID();
        when(platform.listEvents(eq(runId), anyLong())).thenAnswer(invocation -> {
            long after = invocation.getArgument(1);
            if (after < 0) {
                return List.of(event(runId, 0, "run.started"));
            }
            if (after == 0) {
                return List.of(event(runId, 1, "tool.completed"));
            }
            return List.of();
        });
        when(platform.findRun(runId)).thenReturn(Optional.of(run(runId, RunStatus.RUNNING)));
        RecordingEmitter emitter = new RecordingEmitter();
        EventStreamService streams = service(() -> emitter);
        streams.subscribeRun(runId, -1);

        var pool = Executors.newFixedThreadPool(2);
        pool.invokeAll(List.<Callable<Void>>of(
                () -> {
                    streams.onEventsCommitted(new RunEventsCommitted(runId));
                    return null;
                },
                () -> {
                    streams.heartbeatAndCatchUp();
                    return null;
                }));
        pool.shutdownNow();

        assertThat(emitter.payloads).extracting(node -> node.get("cursor").asLong()).containsExactly(0L, 1L);
    }

    @Test
    void illegalRunLastEventIdIsBadRequest() {
        assertThatThrownBy(() -> EventStreamService.resolveRunCursor("1:0", -1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(EventStreamService.resolveRunCursor("7", -1)).isEqualTo(7L);
        assertThat(EventStreamService.resolveRunCursor(null, -1)).isEqualTo(-1L);
    }

    @Test
    void illegalConversationCursorIsRejectedBeforeSubscribe() {
        RecordingEmitter emitter = new RecordingEmitter();
        EventStreamService streams = service(() -> emitter);
        UUID conversationId = UUID.randomUUID();
        assertThatThrownBy(() -> streams.subscribeConversation(conversationId, "bad"))
                .isInstanceOf(ConversationException.class);
        assertThat(emitter.payloads).isEmpty();
    }

    private EventStreamService service(java.util.function.Supplier<SseEmitter> emitters) {
        return new EventStreamService(platform, conversations, json, Clock.fixed(NOW, ZoneOffset.UTC), emitters);
    }

    private static RunEvent event(UUID runId, long cursor, String type) {
        return new RunEvent(runId, "session-1", cursor, type, NOW, "{}");
    }

    private static Run run(UUID runId, RunStatus status) {
        return new Run(runId, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "{}",
                status, "session-1", 1, NOW, NOW);
    }

    private static Conversation conversation(UUID id, ConversationStatus status) {
        return new Conversation(id, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                status, NOW, NOW);
    }

    static final class RecordingEmitter extends SseEmitter {
        private final List<JsonNode> payloads = new ArrayList<>();
        private final List<String> ids = new ArrayList<>();
        private final List<String> comments = new ArrayList<>();
        private boolean completed;

        RecordingEmitter() {
            super(EventStreamService.EMITTER_TIMEOUT_MILLIS);
        }

        @Override
        public void send(SseEventBuilder builder) throws IOException {
            for (ResponseBodyEmitter.DataWithMediaType item : builder.build()) {
                if (item.getData() instanceof JsonNode node) {
                    payloads.add(node);
                    if (node.has("turnSeq") && node.has("cursor")) {
                        ids.add(node.get("turnSeq").asText() + ":" + node.get("cursor").asText());
                    }
                } else if (item.getData() instanceof String text && text.startsWith(":")) {
                    comments.add(text.strip());
                }
            }
        }

        @Override
        public void complete() {
            completed = true;
            try {
                super.complete();
            } catch (IllegalStateException ignored) {
                // 未 initialize 的 emitter 在单测里 complete 可能已是终态
            }
        }
    }
}
