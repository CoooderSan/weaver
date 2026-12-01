package io.ecochain.weaver.platform.interfaces.http;

import io.ecochain.weaver.platform.application.invocation.InvocationKeyConflictException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import java.net.URI;

@RestControllerAdvice
public class InvocationExceptionAdvice {
    @ExceptionHandler(InvocationKeyConflictException.class)
    ProblemDetail conflict() {
        var problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "Invocation binding conflicts with existing resource state");
        problem.setTitle("Conflict");
        problem.setType(URI.create("https://weaver.ecochain.dev/problems/invocation-key-conflict"));
        return problem;
    }
}
