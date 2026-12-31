package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.ecochain.weaver.platform.application.security.Authorizer;
import io.ecochain.weaver.platform.records.DecisionRecordService;
import io.ecochain.weaver.platform.records.DecisionRecordService.AppendResult;
import io.ecochain.weaver.platform.records.DecisionRecordService.IndexPage;
import io.ecochain.weaver.platform.records.DecisionRecordService.View;
import io.ecochain.weaver.platform.records.DecisionRecordStore;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;

/** 部署范围来自服务端。所有路径在读取证据或解析正文前校验平台角色。 */
@RestController
@RequestMapping("/api/v1/decision-records")
public class DecisionRecordController {
    private static final int MAX_BODY_BYTES = 4 * 1024 * 1024;
    private static final ObjectReader BODY = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build().readerFor(new TypeReference<Map<String, Object>>() {});

    private final DecisionRecordStore store;
    private final Authorizer authorizer;
    private final String businessSystemId;

    public DecisionRecordController(DecisionRecordStore store, Authorizer authorizer,
                                    @Value("${weaver.dsp.business-system-id:}") String businessSystemId) {
        this.store = store;
        this.authorizer = authorizer;
        this.businessSystemId = businessSystemId;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public View create(HttpServletRequest request) throws SQLException {
        return authorized("create", "new").create(body(request));
    }

    @GetMapping("/{recordId}")
    public View read(@PathVariable String recordId, HttpServletRequest request) throws SQLException {
        var service = authorized("read", recordId);
        rejectBody(request);
        rejectQuery(request);
        return service.read(recordId);
    }

    @PostMapping("/{recordId}/events")
    public AppendResult append(@PathVariable String recordId, HttpServletRequest request) throws SQLException {
        return authorized("append", recordId).append(recordId, body(request));
    }

    @GetMapping
    public List<View> find(@RequestParam MultiValueMap<String, String> params,
                           HttpServletRequest request) throws SQLException {
        var service = authorized("list", "collection");
        return service.find(listQuery(params, request));
    }

    @GetMapping("/index/entries")
    public IndexPage index(@RequestParam MultiValueMap<String, String> params,
                           HttpServletRequest request) throws SQLException {
        var service = authorized("list", "collection");
        return service.index(listQuery(params, request));
    }

    private static Map<String, String> listQuery(MultiValueMap<String, String> params, HttpServletRequest request) {
        rejectBody(request);
        if (params.values().stream().anyMatch(values -> values.size() != 1)) {
            throw new IllegalArgumentException("Duplicate decision record filter");
        }
        return params.toSingleValueMap();
    }

    private DecisionRecordService authorized(String action, String id) {
        authorizer.require(action, "decision-record", id);
        if (businessSystemId == null || businessSystemId.isBlank()) {
            throw new AccessDeniedException("Decision record scope is unavailable");
        }
        return new DecisionRecordService(store, businessSystemId);
    }

    private static void rejectQuery(HttpServletRequest request) {
        if (!request.getParameterMap().isEmpty()) throw new IllegalArgumentException("Unexpected query parameter");
    }

    private static void rejectBody(HttpServletRequest request) {
        long length = request.getContentLengthLong();
        try {
            // HTTP/2 可以没有长度头或分块标记。只探测一个字节，不解析请求正文。
            if (length > 0 || request.getHeader("Transfer-Encoding") != null
                    || (length < 0 && request.getInputStream().read() != -1)) {
                throw new IllegalArgumentException("Unexpected request body");
            }
        } catch (IOException failure) {
            throw new IllegalArgumentException("Unreadable request body");
        }
    }

    private static Map<String, Object> body(HttpServletRequest request) {
        rejectQuery(request);
        if (request.getContentType() == null) throw new IllegalArgumentException("Expected JSON");
        var type = MediaType.parseMediaType(request.getContentType());
        if (!MediaType.APPLICATION_JSON.includes(type)
                || (type.getCharset() != null && !StandardCharsets.UTF_8.equals(type.getCharset()))) {
            throw new IllegalArgumentException("Expected UTF-8 JSON");
        }
        if (request.getContentLengthLong() > MAX_BODY_BYTES) throw new IllegalArgumentException("Record request too large");
        try {
            byte[] bytes = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
            if (bytes.length > MAX_BODY_BYTES) throw new IllegalArgumentException("Record request too large");
            String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            return BODY.readValue(json);
        } catch (IOException failure) {
            throw new IllegalArgumentException("Invalid record request");
        }
    }
}
