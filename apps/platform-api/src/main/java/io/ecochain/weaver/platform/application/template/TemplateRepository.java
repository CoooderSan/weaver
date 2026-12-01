package io.ecochain.weaver.platform.application.template;

import com.fasterxml.jackson.databind.JsonNode;
import io.ecochain.weaver.platform.application.publication.PublicationRequest;
import java.util.Optional;
import java.util.UUID;

public interface TemplateRepository {
    record Result(boolean created,JsonNode value) {}
    Optional<JsonNode> replay(String principal,String operation,String key,String hash);
    JsonNode get(UUID id);
    JsonNode version(UUID templateId,UUID id);
    JsonNode list(TemplatePageQuery query);
    JsonNode versions(UUID templateId,TemplatePageQuery query);
    Result write(String principal,String operation,String key,UUID templateId,TemplateRequest request,PublicationRequest.Approved approved);
}
