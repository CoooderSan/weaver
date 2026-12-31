package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.ecochain.weaver.platform.application.lockfile.LockDigest;
import io.ecochain.weaver.platform.application.lockfile.LockfileApi;
import io.ecochain.weaver.platform.application.lockfile.LockfileException;
import io.ecochain.weaver.platform.application.lockfile.LockfileJsonFields;
import io.ecochain.weaver.platform.application.lockfile.PnpmLockDocuments;
import io.ecochain.weaver.platform.application.lockfile.PnpmLockPinValidator;
import io.ecochain.weaver.platform.application.publication.WeaverCanonicalJson;
import io.ecochain.weaver.platform.domain.model.LockBuildStatus;
import io.ecochain.weaver.platform.domain.model.LockFailureCode;
import io.ecochain.weaver.platform.domain.model.LockSourceKind;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;

import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 有界 JSON 读入；拒绝未知字段、重复键和 lockVersion 回传
 */
@Component
public final class LockfileRequestReader {
    private static final int MAX_ENVELOPE_BYTES = WeaverCanonicalJson.MAX_BYTES + 65_536;
    private static final Pattern DIGEST = Pattern.compile("^sha256:[a-f0-9]{64}$");
    private static final Pattern IMAGE_REF = Pattern.compile("^[A-Za-z0-9._:/-]+@sha256:[a-f0-9]{64}$");
    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .streamReadConstraints(StreamReadConstraints.builder()
                            .maxNestingDepth(8)
                            .maxStringLength(WeaverCanonicalJson.MAX_BYTES)
                            .maxNameLength(256)
                            .maxNumberLength(32)
                            .build())
                    .build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    /**
     * 读取平台贡献 JSON，并完成 YAML/v9/exact pin 静态检查
     *
     * @param request HTTP 请求
     * @return 已校验命令
     */
    public LockfileApi.ContributionCommand readContribution(HttpServletRequest request) {
        JsonNode document = readObject(request, MAX_ENVELOPE_BYTES,
                Set.of(LockfileJsonFields.SOURCE_KIND, LockfileJsonFields.SOURCE_ID,
                        LockfileJsonFields.VERSION, LockfileJsonFields.LOCKFILE),
                Set.of(LockfileJsonFields.SOURCE_KIND, LockfileJsonFields.SOURCE_ID,
                        LockfileJsonFields.VERSION, LockfileJsonFields.LOCKFILE));
        LockSourceKind sourceKind = LockSourceKind.fromWire(text(document.get(LockfileJsonFields.SOURCE_KIND), 32))
                .orElseThrow(() -> new LockfileException(LockfileException.Kind.INVALID_REQUEST));
        String sourceId = label(document.get(LockfileJsonFields.SOURCE_ID), 160);
        String version = label(document.get(LockfileJsonFields.VERSION), 100);
        String lockfileText = text(document.get(LockfileJsonFields.LOCKFILE), WeaverCanonicalJson.MAX_BYTES);
        var parsed = PnpmLockDocuments.parse(lockfileText);
        PnpmLockPinValidator.validate(parsed);
        return new LockfileApi.ContributionCommand(sourceKind, sourceId, version, lockfileText, LockDigest.of(parsed));
    }

    public LockfileApi.RetryCommand readRetry(HttpServletRequest request) {
        Set<String> fields = Set.of(LockfileJsonFields.STATE_DIGEST, "expectedAttempts");
        JsonNode document = readObject(request, 16_384, fields, fields);
        String digest = text(document.get(LockfileJsonFields.STATE_DIGEST), 71);
        JsonNode attempts = document.get("expectedAttempts");
        if (!DIGEST.matcher(digest).matches() || !attempts.isIntegralNumber() || !attempts.canConvertToInt()
                || attempts.intValue() < LockfileApi.AUTO_BUILD_ATTEMPTS || attempts.intValue() == Integer.MAX_VALUE) {
            throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
        }
        return new LockfileApi.RetryCommand(digest, attempts.intValue());
    }

    /**
     * 读取构建回传；出现 lockVersion 字段一律 400，发号权在 Weaver
     *
     * @param request HTTP 请求
     * @return 回传命令
     */
    public LockfileApi.BuildCallback readBuild(HttpServletRequest request) {
        JsonNode document = readObject(request, 16_384,
                Set.of(LockfileJsonFields.STATE_DIGEST, LockfileJsonFields.BUILD_STATUS,
                        LockfileJsonFields.IMAGE_REF, LockfileJsonFields.FAILURE_CODE, "expectedAttempts"),
                Set.of(LockfileJsonFields.STATE_DIGEST, LockfileJsonFields.BUILD_STATUS));
        String stateDigest = text(document.get(LockfileJsonFields.STATE_DIGEST), 71);
        if (!DIGEST.matcher(stateDigest).matches()) {
            throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
        }
        LockBuildStatus buildStatus = LockBuildStatus.fromWire(text(document.get(LockfileJsonFields.BUILD_STATUS), 16))
                .orElseThrow(() -> new LockfileException(LockfileException.Kind.INVALID_REQUEST));
        JsonNode imageNode = document.get(LockfileJsonFields.IMAGE_REF);
        JsonNode failureNode = document.get(LockfileJsonFields.FAILURE_CODE);
        if (buildStatus == LockBuildStatus.READY) {
            if (document.has("expectedAttempts") || failureNode != null || imageNode == null || !imageNode.isTextual()
                    || !IMAGE_REF.matcher(imageNode.textValue()).matches()) {
                throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
            }
            return new LockfileApi.BuildCallback(stateDigest, buildStatus, imageNode.textValue(), null);
        }
        if (imageNode != null || failureNode == null || !failureNode.isTextual()) {
            throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
        }
        LockFailureCode failureCode = LockFailureCode.fromBuilderWire(failureNode.textValue())
                .orElseThrow(() -> new LockfileException(LockfileException.Kind.INVALID_REQUEST));
        JsonNode attempts = document.get("expectedAttempts");
        if (attempts != null && (!attempts.isIntegralNumber() || !attempts.canConvertToInt()
                || attempts.intValue() < 0 || attempts.intValue() == Integer.MAX_VALUE)) {
            throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
        }
        return new LockfileApi.BuildCallback(stateDigest, buildStatus, null, failureCode,
                attempts == null ? null : attempts.intValue());
    }

    /**
     * 读取有界 JSON 对象并拒绝未知字段
     *
     * @param request HTTP 请求
     * @param maxBytes 正文上限
     * @param allowed 允许字段
     * @param required 必填字段
     * @return 根对象
     */
    private static JsonNode readObject(HttpServletRequest request, int maxBytes, Set<String> allowed, Set<String> required) {
        try {
            MediaType type = MediaType.parseMediaType(request.getContentType());
            if (!isJson(type) || request.getHeader("Content-Encoding") != null
                    || request.getContentLengthLong() > maxBytes) {
                throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
            }
            byte[] bytes = request.getInputStream().readNBytes(maxBytes + 1);
            if (bytes.length > maxBytes) {
                throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
            }
            String body = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
            JsonNode document = JSON.readTree(body);
            if (document == null || !document.isObject()) {
                throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
            }
            document.fieldNames().forEachRemaining(name -> {
                if (!allowed.contains(name)) {
                    throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
                }
            });
            for (String name : required) {
                if (!document.has(name)) {
                    throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
                }
            }
            return document;
        } catch (LockfileException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
        }
    }

    /**
     * @param type Content-Type
     * @return 是否为 UTF-8 JSON
     */
    private static boolean isJson(MediaType type) {
        return type.getType().equalsIgnoreCase("application")
                && type.getSubtype().equalsIgnoreCase("json")
                && type.getParameters().keySet().stream().allMatch(name -> name.equalsIgnoreCase("charset"))
                && (type.getCharset() == null || StandardCharsets.UTF_8.equals(type.getCharset()));
    }

    /**
     * @param node JSON 节点
     * @param max UTF-16 与 UTF-8 上限
     * @return 非空文本
     */
    private static String text(JsonNode node, int max) {
        if (node == null || !node.isTextual()) {
            throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
        }
        String value = node.textValue();
        if (value.isEmpty() || value.length() > max
                || value.getBytes(StandardCharsets.UTF_8).length > max) {
            throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
        }
        return value;
    }

    /**
     * @param node JSON 节点
     * @param max 标签长度
     * @return 不含 ISO 控制符的标签
     */
    private static String label(JsonNode node, int max) {
        String value = text(node, max);
        if (value.codePoints().anyMatch(Character::isISOControl)) {
            throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
        }
        return value;
    }
}
