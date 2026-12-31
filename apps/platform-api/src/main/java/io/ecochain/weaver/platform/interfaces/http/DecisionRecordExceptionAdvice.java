package io.ecochain.weaver.platform.interfaces.http;

import io.ecochain.weaver.platform.records.DecisionRecordConflictException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.net.URI;
import java.sql.SQLException;
import java.util.NoSuchElementException;

/** 参数及权限错误沿用 ApiExceptionHandler。此处不回显原件、事件键或数据库异常。 */
@RestControllerAdvice(assignableTypes = DecisionRecordController.class)
public class DecisionRecordExceptionAdvice {
    @ExceptionHandler(NoSuchElementException.class)
    ProblemDetail notFound() {
        return problem(HttpStatus.NOT_FOUND, "not-found", "Decision record not found");
    }

    @ExceptionHandler(DecisionRecordConflictException.class)
    ProblemDetail conflict() {
        return problem(HttpStatus.CONFLICT, "conflict", "The request conflicts with recorded evidence");
    }

    @ExceptionHandler(SQLException.class)
    ProblemDetail storageFailure() {
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "decision-record-storage", "Decision record operation failed");
    }

    private static ProblemDetail problem(HttpStatus status, String type, String detail) {
        var problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(URI.create("https://weaver.ecochain.dev/problems/" + type));
        return problem;
    }
}
