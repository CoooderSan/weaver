package io.ecochain.weaver.platform.interfaces.http;

import io.ecochain.weaver.platform.application.admission.DeploymentAdmissionException;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.*;
import java.net.URI;

@RestControllerAdvice
public final class DeploymentAdmissionAdvice {
    @ExceptionHandler(DeploymentAdmissionException.class)
    public ProblemDetail failure(DeploymentAdmissionException failure) {
        var problem=ProblemDetail.forStatus(failure.kind().status);
        problem.setType(URI.create("https://weaver.ecochain.dev/problems/"+failure.kind().code));
        problem.setTitle("Deployment admission request could not be completed");
        problem.setProperty("code",failure.kind().code);
        return problem;
    }
}
