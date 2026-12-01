package io.ecochain.weaver.platform.interfaces.http;

import io.ecochain.weaver.platform.application.lockfile.LockfileException;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.net.URI;

/**
 * lockfile 失败映射为 RFC 9457；不回显 YAML 或构建细节
 */
@RestControllerAdvice
public final class LockfileExceptionAdvice {
    /**
     * @param failure 已消毒的 lockfile 失败
     * @return RFC 9457 ProblemDetail，含稳定 code
     */
    @ExceptionHandler(LockfileException.class)
    public ProblemDetail lockfileFailure(LockfileException failure) {
        ProblemDetail problem = ProblemDetail.forStatus(failure.kind().status);
        problem.setType(URI.create("https://weaver.ecochain.dev/problems/" + failure.kind().code));
        problem.setTitle("Lockfile request could not be completed");
        problem.setProperty("code", failure.kind().code);
        return problem;
    }
}
