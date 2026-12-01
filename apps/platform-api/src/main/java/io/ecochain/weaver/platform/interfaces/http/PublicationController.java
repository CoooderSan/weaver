package io.ecochain.weaver.platform.interfaces.http;

import io.ecochain.weaver.platform.application.RunQueryParser;
import io.ecochain.weaver.platform.application.publication.AgentAdmissionProtocol;
import io.ecochain.weaver.platform.application.publication.PublicationException;
import io.ecochain.weaver.platform.application.publication.PublicationService;
import io.ecochain.weaver.platform.application.publication.WeaverCanonicalJson;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

@RestController
public final class PublicationController {
    private final PublicationService service;
    public PublicationController(PublicationService service) { this.service = service; }

    @PostMapping("/api/v1/agents/{agentId}/publications")
    public ResponseEntity<ApiDtos.AgentVersionResponse> publish(@PathVariable String agentId, HttpServletRequest request) {
        String key = request.getHeader("Idempotency-Key");
        String body;
        try {
            MediaType type = MediaType.parseMediaType(request.getContentType());
            if (!type.getType().equalsIgnoreCase("application") || !type.getSubtype().equalsIgnoreCase("json")
                    || type.getParameters().keySet().stream().anyMatch(name -> !name.equalsIgnoreCase("charset"))
                    || (type.getCharset() != null && !StandardCharsets.UTF_8.equals(type.getCharset()))
                    || request.getHeader("Content-Encoding") != null
                    || request.getContentLengthLong() > WeaverCanonicalJson.MAX_BYTES
                    || java.util.Collections.list(request.getHeaders("Idempotency-Key")).size() != 1)
                throw new IllegalArgumentException();
            byte[] bytes = request.getInputStream().readNBytes(WeaverCanonicalJson.MAX_BYTES + 1);
            if (bytes.length > WeaverCanonicalJson.MAX_BYTES) throw new IllegalArgumentException();
            body = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (IOException | IllegalArgumentException failure) {
            throw new PublicationException(PublicationException.Kind.INVALID_REQUEST);
        }
        var result = service.publish(RunQueryParser.id(agentId), key, body);
        var version = result.version();
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(new ApiDtos.AgentVersionResponse(version.id(), version.agentId(), version.version(), version.artifactUri(),
                        version.digest(), AgentAdmissionProtocol.readJson(version.manifestJson()), version.createdAt()));
    }
}
