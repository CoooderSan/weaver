package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.ecochain.weaver.platform.application.admission.DeploymentAdmissionException;
import io.ecochain.weaver.platform.application.publication.WeaverCanonicalJson;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Validator;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/** Preserve numeric types and reject duplicate keys before JsonNode could discard them. */
@Component
public final class DeploymentRequestReader {
    private static final JsonMapper JSON=JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(33)
                    .maxStringLength(WeaverCanonicalJson.MAX_BYTES).maxNumberLength(1000).build()).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,DeserializationFeature.USE_BIG_INTEGER_FOR_INTS,
                    DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    private final Validator validator;
    public DeploymentRequestReader(Validator validator) { this.validator=validator; }
    public record Request(ApiDtos.CreateDeploymentRequest body,String key) {}

    /**
     * 读取 Deployment 创建请求；允许可选 sibling {@code mcpServers}，拒绝其他未知字段
     *
     * @param request HTTP 请求
     * @return 解析后的 body 与幂等键
     */
    public Request read(HttpServletRequest request) {
        try {
            MediaType type=MediaType.parseMediaType(request.getContentType());
            if(!type.getType().equalsIgnoreCase("application")||!type.getSubtype().equalsIgnoreCase("json")
                    ||type.getParameters().keySet().stream().anyMatch(name->!name.equalsIgnoreCase("charset"))
                    ||type.getCharset()!=null&&!StandardCharsets.UTF_8.equals(type.getCharset())
                    ||request.getHeader("Content-Encoding")!=null||request.getContentLengthLong()>WeaverCanonicalJson.MAX_BYTES
                    ||Collections.list(request.getHeaders("Idempotency-Key")).size()>1) throw new IllegalArgumentException();
            byte[] bytes=request.getInputStream().readNBytes(WeaverCanonicalJson.MAX_BYTES+1);
            if(bytes.length>WeaverCanonicalJson.MAX_BYTES) throw new IllegalArgumentException();
            String body=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            var node=JSON.readTree(body);
            // exact-4 configuration 仍为必填；mcpServers 为可选 sibling，不得混入 configuration
            requireCreateFields(node);
            if(!node.path("name").isTextual()||!node.path("agentVersionId").isTextual()
                    ||!node.path("runtimeId").isTextual()||!node.path("configuration").isObject()) throw new IllegalArgumentException();
            var value=JSON.treeToValue(node,ApiDtos.CreateDeploymentRequest.class);
            if(!validator.validate(value).isEmpty()) throw new IllegalArgumentException();
            return new Request(value,request.getHeader("Idempotency-Key"));
        } catch(java.io.IOException|IllegalArgumentException invalid) {
            throw new DeploymentAdmissionException(DeploymentAdmissionException.Kind.INVALID_REQUEST);
        }
    }

    private static void requireCreateFields(JsonNode node) {
        if(node==null||!node.isObject()) throw new IllegalArgumentException();
        Set<String> keys=new HashSet<>();
        node.fieldNames().forEachRemaining(keys::add);
        if(!keys.containsAll(Set.of("name","agentVersionId","runtimeId","configuration"))) throw new IllegalArgumentException();
        Set<String> allowed=new HashSet<>(Set.of("name","agentVersionId","runtimeId","configuration","mcpServers"));
        if(!allowed.containsAll(keys)) throw new IllegalArgumentException();
        int expected=keys.contains("mcpServers")?5:4;
        if(keys.size()!=expected) throw new IllegalArgumentException();
    }
}
