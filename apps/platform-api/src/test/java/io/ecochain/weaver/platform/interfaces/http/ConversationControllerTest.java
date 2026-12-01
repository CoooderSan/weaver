package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.ecochain.weaver.platform.application.conversation.ConversationException;
import io.ecochain.weaver.platform.application.conversation.ConversationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ConversationControllerTest {
    private static final UUID CONVERSATION = UUID.fromString("00000000-0000-0000-0000-0000000000a1");
    private static final String BODY = "{\"deploymentId\":\"00000000-0000-0000-0000-0000000000b1\"}";

    private ConversationService service;
    private EventStreamService eventStreams;
    private MockMvc mvc;
    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void setUp() {
        service = mock(ConversationService.class);
        eventStreams = mock(EventStreamService.class);
        mvc = MockMvcBuilders.standaloneSetup(new ConversationController(service, eventStreams))
                .setControllerAdvice(new ConversationExceptionAdvice())
                .build();
    }

    @Test
    void createRequiresExactlyOneIdempotencyKey() throws Exception {
        mvc.perform(post("/api/v1/conversations").contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("conversation.invalid-request"));

        mvc.perform(post("/api/v1/conversations").contentType(MediaType.APPLICATION_JSON).content(BODY)
                        .header("Idempotency-Key", "k1").header("Idempotency-Key", "k2"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void createRejectsNonJsonContentType() throws Exception {
        mvc.perform(post("/api/v1/conversations").contentType(MediaType.TEXT_PLAIN).content(BODY)
                        .header("Idempotency-Key", "k1"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void createReturns201WithTheProjection() throws Exception {
        when(service.create(BODY, "k1")).thenReturn(projection());
        mvc.perform(post("/api/v1/conversations").contentType(MediaType.APPLICATION_JSON).content(BODY)
                        .header("Idempotency-Key", "k1"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(CONVERSATION.toString()))
                .andExpect(jsonPath("$.status").value("ACTIVE"));
    }

    @Test
    void submitTurnReturns202() throws Exception {
        when(service.submitTurn(CONVERSATION, "{\"input\":{\"message\":\"hi\"}}", "r1"))
                .thenReturn(turn());
        mvc.perform(post("/api/v1/conversations/{id}/turns", CONVERSATION)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"input\":{\"message\":\"hi\"}}")
                        .header("Idempotency-Key", "r1"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.seq").value(1))
                .andExpect(jsonPath("$.state").value("QUEUED"));
    }

    @Test
    void invalidConversationIdIsAProblem400() throws Exception {
        mvc.perform(get("/api/v1/conversations/not-a-uuid"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("conversation.invalid-request"));
    }

    @Test
    void eventsPassTheOpaqueCursorThrough() throws Exception {
        when(service.events(CONVERSATION, "2:7")).thenReturn(page());
        when(service.events(CONVERSATION, null)).thenReturn(page());
        mvc.perform(get("/api/v1/conversations/{id}/events", CONVERSATION).param("afterCursor", "2:7"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.nextCursor").doesNotExist());
        mvc.perform(get("/api/v1/conversations/{id}/events", CONVERSATION).accept(MediaType.ALL))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isArray());
        verify(eventStreams, never()).subscribeConversation(any(), any());
    }

    @Test
    void eventsSseUsesLastEventIdAndKeepsJsonAsDefault() throws Exception {
        when(service.events(CONVERSATION, "1:0")).thenReturn(page());
        org.springframework.web.servlet.mvc.method.annotation.SseEmitter emitter =
                new org.springframework.web.servlet.mvc.method.annotation.SseEmitter();
        when(eventStreams.subscribeConversation(CONVERSATION, "1:0")).thenReturn(emitter);

        var async = mvc.perform(get("/api/v1/conversations/{id}/events", CONVERSATION)
                        .param("afterCursor", "0:0")
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .header("Last-Event-ID", "1:0"))
                .andExpect(request().asyncStarted())
                .andReturn();
        emitter.complete();
        mvc.perform(asyncDispatch(async)).andExpect(status().isOk());
        verify(eventStreams).subscribeConversation(CONVERSATION, "1:0");
    }

    @Test
    void eventsSseRejectsAnIllegalCursorBeforeSubscribe() throws Exception {
        when(service.events(CONVERSATION, "bad"))
                .thenThrow(new ConversationException(ConversationException.Kind.INVALID_REQUEST));
        mvc.perform(get("/api/v1/conversations/{id}/events", CONVERSATION)
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .header("Last-Event-ID", "bad"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("conversation.invalid-request"));
        verify(eventStreams, never()).subscribeConversation(any(), any());
    }

    @Test
    void busyClosedAndNotFoundMapToExpectedStatuses() throws Exception {
        when(service.submitTurn(eq(CONVERSATION), any(), eq("r1")))
                .thenThrow(new ConversationException(ConversationException.Kind.BUSY));
        mvc.perform(post("/api/v1/conversations/{id}/turns", CONVERSATION)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"input\":{}}")
                        .header("Idempotency-Key", "r1"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("conversation.busy"));

        when(service.close(CONVERSATION)).thenThrow(new ConversationException(ConversationException.Kind.NOT_FOUND));
        mvc.perform(post("/api/v1/conversations/{id}/close", CONVERSATION))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("conversation.not-found"));
    }

    @Test
    void getTurnsEventsAndCloseAreRouted() throws Exception {
        when(service.get(CONVERSATION)).thenReturn(projection());
        var turnList = json.createObjectNode();
        turnList.putArray("items").addObject().put("seq", 1);
        when(service.turns(CONVERSATION)).thenReturn(turnList);
        when(service.close(CONVERSATION)).thenReturn(projection().put("status", "CLOSED"));

        mvc.perform(get("/api/v1/conversations/{id}", CONVERSATION))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(CONVERSATION.toString()));
        mvc.perform(get("/api/v1/conversations/{id}/turns", CONVERSATION))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/conversations/{id}/close", CONVERSATION))
                .andExpect(status().isOk());
    }

    @Test
    void aBodyOverTheLimitIsRejectedBeforeTheServiceIsCalled() throws Exception {
        String oversized = "{\"input\":\"" + "x".repeat(ConversationController.MAX_BODY_BYTES + 1) + "\"}";
        mvc.perform(post("/api/v1/conversations/{id}/turns", CONVERSATION)
                        .contentType(MediaType.APPLICATION_JSON).content(oversized)
                        .header("Idempotency-Key", "r1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("conversation.invalid-request"));
    }

    @Test
    void aContentEncodingHeaderIsRejected() throws Exception {
        mvc.perform(post("/api/v1/conversations/{id}/turns", CONVERSATION)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"input\":{}}")
                        .header("Idempotency-Key", "r1")
                        .header("Content-Encoding", "gzip"))
                .andExpect(status().isBadRequest());
    }

    private ObjectNode projection() {
        return json.createObjectNode().put("id", CONVERSATION.toString())
                .put("deploymentId", "00000000-0000-0000-0000-0000000000b1")
                .put("status", "ACTIVE");
    }

    private ObjectNode turn() {
        return json.createObjectNode().put("id", UUID.randomUUID().toString())
                .put("conversationId", CONVERSATION.toString())
                .put("seq", 1).put("state", "QUEUED");
    }

    private ObjectNode page() {
        ObjectNode body = json.createObjectNode();
        body.putArray("items").addObject().put("turnSeq", 2).put("cursor", 7);
        body.putNull("nextCursor");
        return body;
    }
}
