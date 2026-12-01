package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.databind.JsonNode;
import io.ecochain.weaver.platform.application.conversation.ConversationException;
import io.ecochain.weaver.platform.application.conversation.ConversationService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * HTTP surface for platform-managed conversations.
 *
 * <p>Creation and turn submission require exactly one {@code Idempotency-Key}
 * header; the key is the conversation-scoped {@code requestId}.</p>
 */
@RestController
@RequestMapping("/api/v1/conversations")
public final class ConversationController {
    static final int MAX_BODY_BYTES = 4 * 1024 * 1024;

    private final ConversationService service;
    private final EventStreamService eventStreams;

    public ConversationController(ConversationService service, EventStreamService eventStreams) {
        this.service = service;
        this.eventStreams = eventStreams;
    }

    @PostMapping
    public ResponseEntity<JsonNode> create(HttpServletRequest request) {
        JsonNode body = service.create(readBody(request), idempotencyKey(request));
        return ResponseEntity.status(201).body(body);
    }

    @PostMapping("/{conversationId}/turns")
    public ResponseEntity<JsonNode> submitTurn(@PathVariable String conversationId, HttpServletRequest request) {
        UUID id = id(conversationId);
        JsonNode body = service.submitTurn(id, readBody(request), idempotencyKey(request));
        return ResponseEntity.status(202).body(body);
    }

    @GetMapping("/{conversationId}")
    public JsonNode get(@PathVariable String conversationId) {
        return service.get(id(conversationId));
    }

    @GetMapping("/{conversationId}/turns")
    public JsonNode turns(@PathVariable String conversationId) {
        return service.turns(id(conversationId));
    }

    @GetMapping("/{conversationId}/events")
    public JsonNode events(@PathVariable String conversationId,
                           @org.springframework.web.bind.annotation.RequestParam(required = false) String afterCursor) {
        return service.events(id(conversationId), afterCursor);
    }

    @GetMapping(value = "/{conversationId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamEvents(@PathVariable String conversationId,
                                   @org.springframework.web.bind.annotation.RequestParam(required = false) String afterCursor,
                                   @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId) {
        UUID conversation = id(conversationId);
        String cursor = (lastEventId == null || lastEventId.isBlank()) ? afterCursor : lastEventId;
        // Last-Event-ID 优先；非法游标由 events() 打成 400，再订阅跨 turn 的同一条流
        service.events(conversation, cursor);
        return eventStreams.subscribeConversation(conversation, cursor);
    }

    @PostMapping("/{conversationId}/close")
    public JsonNode close(@PathVariable String conversationId) {
        return service.close(id(conversationId));
    }

    private static UUID id(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException invalid) {
            throw new ConversationException(ConversationException.Kind.INVALID_REQUEST);
        }
    }

    private static String idempotencyKey(HttpServletRequest request) {
        var headers = java.util.Collections.list(request.getHeaders("Idempotency-Key"));
        if (headers.size() != 1) throw new ConversationException(ConversationException.Kind.INVALID_REQUEST);
        return headers.get(0);
    }

    private static String readBody(HttpServletRequest request) {
        MediaType type;
        try {
            type = MediaType.parseMediaType(request.getContentType());
        } catch (RuntimeException invalid) {
            throw new ConversationException(ConversationException.Kind.INVALID_REQUEST);
        }
        if (!type.getType().equalsIgnoreCase("application")
                || !type.getSubtype().equalsIgnoreCase("json")
                || request.getHeader("Content-Encoding") != null
                || request.getContentLengthLong() > MAX_BODY_BYTES) {
            throw new ConversationException(ConversationException.Kind.INVALID_REQUEST);
        }
        try {
            byte[] bytes = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
            if (bytes.length > MAX_BODY_BYTES) {
                throw new ConversationException(ConversationException.Kind.INVALID_REQUEST);
            }
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new ConversationException(ConversationException.Kind.INVALID_REQUEST);
        }
    }
}
