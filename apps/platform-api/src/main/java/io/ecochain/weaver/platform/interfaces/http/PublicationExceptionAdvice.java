package io.ecochain.weaver.platform.interfaces.http;

import io.ecochain.weaver.platform.application.publication.PublicationException;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import java.net.URI;

@RestControllerAdvice
public final class PublicationExceptionAdvice {
    @ExceptionHandler(PublicationException.class)
    public ProblemDetail publicationFailure(PublicationException failure) {
        ProblemDetail problem = ProblemDetail.forStatus(failure.kind().status);
        problem.setType(URI.create("https://weaver.ecochain.dev/problems/" + failure.kind().code));
        problem.setTitle("Agent publication request could not be completed");
        problem.setProperty("code", failure.kind().code);
        return problem;
    }
}
