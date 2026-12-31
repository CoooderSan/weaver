package io.ecochain.weaver.platform.interfaces.http;

import io.ecochain.weaver.platform.application.lockfile.LockfileException;
import io.ecochain.weaver.platform.application.lockfile.LockfileFixtures;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/**
 * 读入边界：拒绝未知字段、非 JSON、超长、坏 digest 与发号字段
 */
class LockfileRequestReaderTest {
    private static final String DIGEST = "sha256:" + "a".repeat(64);
    private final LockfileRequestReader reader = new LockfileRequestReader();

    @Test
    void optionalFailureCounterIsBounded() {
        String body = """
                {"stateDigest":"%s","buildStatus":"failed","failureCode":"BUILD_FAILED","expectedAttempts":%s}
                """;
        org.assertj.core.api.Assertions.assertThat(reader.readBuild(json(body.formatted(DIGEST, "0")))
                .expectedAttempts()).isZero();
        for (String invalid : java.util.List.of("-1", "2147483647", "false", "null", "1.5")) {
            assertInvalidBuild(body.formatted(DIGEST, invalid));
        }
    }

    @Test
    void buildRejectsBadDigestReadyFailureMixAndFailedImage() {
        assertInvalidBuild("{\"stateDigest\":\"sha256:short\",\"buildStatus\":\"ready\",\"imageRef\":\""
                + LockfileFixtures.imageRef('a') + "\"}");
        assertInvalidBuild("{\"stateDigest\":\"" + DIGEST
                + "\",\"buildStatus\":\"ready\",\"imageRef\":\"" + LockfileFixtures.imageRef('a')
                + "\",\"failureCode\":\"BUILD_FAILED\"}");
        assertInvalidBuild("{\"stateDigest\":\"" + DIGEST
                + "\",\"buildStatus\":\"failed\",\"failureCode\":\"BUILD_FAILED\",\"imageRef\":\""
                + LockfileFixtures.imageRef('a') + "\"}");
        assertInvalidBuild("{\"stateDigest\":\"" + DIGEST + "\",\"buildStatus\":\"failed\"}");
    }

    @Test
    void rejectsNonJsonEncodingOversizeArrayMissingFieldAndControlChars() {
        MockHttpServletRequest text = json("{}");
        text.setContentType("text/plain");
        assertInvalid(() -> reader.readBuild(text));
        MockHttpServletRequest gzip = json("{\"stateDigest\":\"" + DIGEST + "\",\"buildStatus\":\"failed\",\"failureCode\":\"BUILD_FAILED\"}");
        gzip.addHeader("Content-Encoding", "gzip");
        assertInvalid(() -> reader.readBuild(gzip));
        MockHttpServletRequest hugeHeader = json("{}");
        hugeHeader.addHeader("Content-Length", "20000");
        assertInvalid(() -> reader.readBuild(hugeHeader));
        MockHttpServletRequest overflow = new MockHttpServletRequest();
        overflow.setContentType("application/json");
        overflow.setContent(("{\"k\":\"" + "x".repeat(16_360) + "\"}").getBytes(StandardCharsets.UTF_8));
        assertInvalid(() -> reader.readBuild(overflow));
        assertInvalid(() -> reader.readBuild(json("[]")));
        assertInvalid(() -> reader.readBuild(json("{\"buildStatus\":\"failed\"}")));
        assertInvalid(() -> reader.readBuild(json("{")));
        MockHttpServletRequest contribution = json("""
                {"sourceKind":"platform","sourceId":"a\\u0001","version":"v1","lockfile":"x"}
                """);
        assertInvalid(() -> reader.readContribution(contribution));
        MockHttpServletRequest emptyId = json("""
                {"sourceKind":"platform","sourceId":"","version":"v1","lockfile":"x"}
                """);
        assertInvalid(() -> reader.readContribution(emptyId));
        MockHttpServletRequest numericKind = json("""
                {"sourceKind":1,"sourceId":"root","version":"v1","lockfile":"x"}
                """);
        assertInvalid(() -> reader.readContribution(numericKind));
    }

    /**
     * @param body JSON 正文
     */
    private void assertInvalidBuild(String body) {
        assertInvalid(() -> reader.readBuild(json(body)));
    }

    /**
     * @param action 应抛出 invalid-request 的读入
     */
    private static void assertInvalid(Runnable action) {
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(action::run)
                .extracting(LockfileException::kind)
                .isEqualTo(LockfileException.Kind.INVALID_REQUEST);
    }

    /**
     * @param body JSON 正文
     * @return application/json 请求
     */
    private static MockHttpServletRequest json(String body) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setContentType("application/json");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        return request;
    }
}
