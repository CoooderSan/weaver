package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.databind.JsonNode;
import io.ecochain.weaver.platform.application.RunQueryParser;
import io.ecochain.weaver.platform.application.publication.WeaverCanonicalJson;
import io.ecochain.weaver.platform.application.template.TemplateException;
import io.ecochain.weaver.platform.application.template.TemplateService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/agent-templates")
public final class TemplateController {
    private final TemplateService service;
    public TemplateController(TemplateService service) { this.service=service; }
    @GetMapping public JsonNode list(@RequestParam MultiValueMap<String,String> params) { return service.list(query(params)); }
    @GetMapping("/{id}") public JsonNode get(@PathVariable String id) { return service.get(RunQueryParser.id(id)); }
    @GetMapping("/{id}/versions") public JsonNode versions(@PathVariable String id,@RequestParam MultiValueMap<String,String> params) {
        return service.versions(RunQueryParser.id(id),query(params));
    }
    @GetMapping("/{id}/versions/{versionId}") public JsonNode version(@PathVariable String id,@PathVariable String versionId) {
        return service.version(RunQueryParser.id(id),RunQueryParser.id(versionId));
    }
    @PostMapping public ResponseEntity<JsonNode> create(HttpServletRequest request) { return write(null,"template.create",request); }
    @PutMapping("/{id}/draft") public ResponseEntity<JsonNode> save(@PathVariable String id,HttpServletRequest request) {
        return write(RunQueryParser.id(id),"template.save",request);
    }
    @PostMapping("/{id}/publications") public ResponseEntity<JsonNode> publish(@PathVariable String id,HttpServletRequest request) {
        return write(RunQueryParser.id(id),"template.publish",request);
    }
    private ResponseEntity<JsonNode> write(UUID id,String operation,HttpServletRequest request) {
        String body;
        try {
            MediaType type=MediaType.parseMediaType(request.getContentType());
            if(!type.getType().equalsIgnoreCase("application") || !type.getSubtype().equalsIgnoreCase("json")
                    || type.getParameters().keySet().stream().anyMatch(name->!name.equalsIgnoreCase("charset"))
                    || type.getCharset()!=null && !StandardCharsets.UTF_8.equals(type.getCharset())
                    || request.getHeader("Content-Encoding")!=null || request.getContentLengthLong()>WeaverCanonicalJson.MAX_BYTES
                    || Collections.list(request.getHeaders("Idempotency-Key")).size()!=1) throw new IllegalArgumentException();
            byte[] bytes=request.getInputStream().readNBytes(WeaverCanonicalJson.MAX_BYTES+1);
            if(bytes.length>WeaverCanonicalJson.MAX_BYTES) throw new IllegalArgumentException();
            body=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch(IOException | IllegalArgumentException invalid) { throw new TemplateException(TemplateException.Kind.INVALID_REQUEST); }
        var result=service.write(id,operation,request.getHeader("Idempotency-Key"),body);
        return ResponseEntity.status(result.created()&&!operation.equals("template.save")?201:200).body(result.value());
    }
    private static Map<String,String> query(MultiValueMap<String,String> values) {
        if(values.values().stream().anyMatch(value->value.size()!=1)) throw new TemplateException(TemplateException.Kind.INVALID_REQUEST);
        return values.toSingleValueMap();
    }
}
