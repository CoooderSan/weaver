package io.ecochain.weaver.platform.interfaces.http;

import io.ecochain.weaver.platform.application.AgentVersionAlreadyExistsException;
import io.ecochain.weaver.platform.application.AgentVersionDigestAlreadyExistsException;
import io.ecochain.weaver.platform.application.CallbackConflictException;
import io.ecochain.weaver.platform.application.ResourceNotFoundException;
import io.ecochain.weaver.platform.application.invocation.InvokerAccessException;
import io.ecochain.weaver.platform.infrastructure.persistence.repository.IdempotencyConflictException;
import jakarta.validation.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.net.URI;

@RestControllerAdvice
public class ApiExceptionHandler {
    @ExceptionHandler(ResourceNotFoundException.class)
    ProblemDetail notFound(ResourceNotFoundException failure) {
        return problem(HttpStatus.NOT_FOUND, "Resource not found", failure.getMessage(), "not-found");
    }

    @ExceptionHandler({CallbackConflictException.class, IdempotencyConflictException.class,
            AgentVersionAlreadyExistsException.class, AgentVersionDigestAlreadyExistsException.class,
            DataIntegrityViolationException.class})
    ProblemDetail conflict(Exception failure) {
        return problem(HttpStatus.CONFLICT, "Conflict", "The request conflicts with existing resource state", "conflict");
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, ConstraintViolationException.class,
            IllegalArgumentException.class,
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class,
            org.springframework.http.converter.HttpMessageNotReadableException.class})
    ProblemDetail invalid(Exception failure) {
        return problem(HttpStatus.BAD_REQUEST, "Invalid request", "Check request fields, filters and pagination cursor", "invalid-request");
    }

    @ExceptionHandler(AccessDeniedException.class)
    ProblemDetail forbidden(AccessDeniedException failure) {
        return problem(HttpStatus.FORBIDDEN, "Forbidden", failure.getMessage(), "forbidden");
    }

    /**
     * 调用方凭证缺失/无效为 401，已认证但未绑定为 403。详情不含密钥。
     *
     * @param failure 调用方访问失败
     * @return RFC 9457 问题详情
     */
    @ExceptionHandler(InvokerAccessException.class)
    ProblemDetail invoker(InvokerAccessException failure) {
        String type = failure.problemType() != null ? failure.problemType() : switch (failure.status()) {
            case UNAUTHORIZED -> "invoker-credential-required";
            case CONFLICT -> "invoker-credential-already-active";
            default -> "invoker-not-bound";
        };
        ProblemDetail result = problem(failure.status(), failure.status().getReasonPhrase(), failure.getMessage(), type);
        if (failure.runId() != null) {
            result.setProperty("runId", failure.runId().toString());
        }
        return result;
    }

    private ProblemDetail problem(HttpStatus status, String title, String detail, String type) {
        ProblemDetail result = ProblemDetail.forStatusAndDetail(status, detail == null ? title : detail);
        result.setTitle(title);
        result.setType(URI.create("https://weaver.ecochain.dev/problems/" + type));
        return result;
    }
}
