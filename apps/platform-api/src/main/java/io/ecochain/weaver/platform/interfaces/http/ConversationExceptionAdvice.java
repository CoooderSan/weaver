package io.ecochain.weaver.platform.interfaces.http;

import io.ecochain.weaver.platform.application.conversation.ConversationException;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.net.URI;

@RestControllerAdvice
public final class ConversationExceptionAdvice {
    @ExceptionHandler(ConversationException.class)
    public ProblemDetail conversationFailure(ConversationException failure) {
        ProblemDetail problem = ProblemDetail.forStatus(status(failure.kind()));
        problem.setType(URI.create("https://weaver.ecochain.dev/problems/conversation-" + code(failure.kind())));
        problem.setTitle("Conversation request could not be completed");
        problem.setProperty("code", "conversation." + code(failure.kind()));
        return problem;
    }

    private static int status(ConversationException.Kind kind) {
        return switch (kind) {
            case INVALID_REQUEST -> 400;
            case NOT_FOUND -> 404;
            case CLOSED, BUSY, IDEMPOTENCY_CONFLICT -> 409;
        };
    }

    private static String code(ConversationException.Kind kind) {
        return switch (kind) {
            case INVALID_REQUEST -> "invalid-request";
            case NOT_FOUND -> "not-found";
            case CLOSED -> "closed";
            case BUSY -> "busy";
            case IDEMPOTENCY_CONFLICT -> "idempotency-conflict";
        };
    }
}
