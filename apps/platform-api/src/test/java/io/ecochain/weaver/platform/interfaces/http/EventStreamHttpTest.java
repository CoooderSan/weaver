package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.application.ControlPlaneService;
import io.ecochain.weaver.platform.application.admission.DeploymentCreationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Run 事件 JSON 默认与 SSE Accept / Last-Event-ID / 鉴权 */
class EventStreamHttpTest {
    private static final UUID RUN = UUID.fromString("00000000-0000-4000-8000-0000000000aa");

    private ControlPlaneService service;
    private EventStreamService eventStreams;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        service = mock(ControlPlaneService.class);
        eventStreams = mock(EventStreamService.class);
        PlatformController controller = new PlatformController(service, new ObjectMapper(),
                mock(DeploymentCreationService.class), mock(DeploymentRequestReader.class), eventStreams, id -> false);
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
    }

    @Test
    void jsonGetRemainsTheDefaultAndDoesNotOpenAStream() throws Exception {
        when(service.listEvents(RUN, -1L)).thenReturn(List.of());
        mvc.perform(get("/api/v1/runs/{id}/events", RUN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.events").isArray());
        mvc.perform(get("/api/v1/runs/{id}/events", RUN).accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.events").isArray());
        mvc.perform(get("/api/v1/runs/{id}/events", RUN).accept(MediaType.ALL))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.events").isArray());
        verify(eventStreams, never()).subscribeRun(eq(RUN), anyLong());
    }

    @Test
    void sseUsesLastEventIdAndClosesWhenTheEmitterCompletes() throws Exception {
        when(service.listEvents(RUN, 7L)).thenReturn(List.of());
        SseEmitter emitter = new SseEmitter();
        when(eventStreams.subscribeRun(RUN, 7L)).thenReturn(emitter);

        var async = mvc.perform(get("/api/v1/runs/{id}/events", RUN)
                        .param("afterCursor", "1")
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .header("Last-Event-ID", "7"))
                .andExpect(request().asyncStarted())
                .andReturn();
        emitter.complete();
        mvc.perform(asyncDispatch(async)).andExpect(status().isOk());
        verify(eventStreams).subscribeRun(RUN, 7L);
        verify(service, never()).cancelRun(any(), any(), anyString());
    }

    @Test
    void illegalLastEventIdIs400AndForbiddenIs403() throws Exception {
        mvc.perform(get("/api/v1/runs/{id}/events", RUN)
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .header("Last-Event-ID", "1:0"))
                .andExpect(status().isBadRequest());
        verify(eventStreams, never()).subscribeRun(eq(RUN), anyLong());

        when(service.listEvents(RUN, -1L)).thenThrow(new AccessDeniedException("denied"));
        mvc.perform(get("/api/v1/runs/{id}/events", RUN).accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isForbidden());
    }
}
