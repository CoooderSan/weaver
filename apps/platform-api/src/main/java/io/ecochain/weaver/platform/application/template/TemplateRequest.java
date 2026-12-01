package io.ecochain.weaver.platform.application.template;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.ecochain.weaver.platform.application.publication.*;
import java.util.UUID;

public record TemplateRequest(JsonNode value, String hash) {
    public static TemplateRequest parse(UUID target, String operation, String body) {
        try {
            JsonNode value = AgentAdmissionProtocol.readJson(body);
            if (operation.equals("template.publish")) {
                AgentAdmissionProtocol.fields(value,"expectedRevision","version","runtimeId","catalogDigest");
                PublicationRequest.text(value.get("version"),100);
                AgentAdmissionProtocol.uuid(value.get("runtimeId"));
                AgentAdmissionProtocol.digest(AgentAdmissionProtocol.string(value.get("catalogDigest"),71));
            } else {
                if (operation.equals("template.create")) AgentAdmissionProtocol.fields(value,"name","description","draft");
                else AgentAdmissionProtocol.fields(value,"name","description","draft","expectedRevision");
                PublicationRequest.text(value.get("name"),160);
                if (!value.path("description").isTextual() || value.get("description").textValue().length()>4000
                        || value.get("description").textValue().indexOf('\0')>=0)
                    throw new IllegalArgumentException();
                JsonNode draft = AgentAdmissionProtocol.fields(value.get("draft"),"compositionId","runtimeReleaseDigest","definition");
                if (!AgentAdmissionProtocol.string(draft.get("compositionId"),128).matches("[a-zA-Z0-9][a-zA-Z0-9._:@/-]{0,127}"))
                    throw new IllegalArgumentException();
                AgentAdmissionProtocol.digest(AgentAdmissionProtocol.string(draft.get("runtimeReleaseDigest"),71));
                AgentAdmissionProtocol.definition(draft.get("definition"));
            }
            if (!operation.equals("template.create") && (!value.path("expectedRevision").isIntegralNumber()
                    || value.path("expectedRevision").longValue()<1 || value.path("expectedRevision").longValue()>9007199254740991L))
                throw new IllegalArgumentException();
            ObjectNode identity = JsonNodeFactory.instance.objectNode().put("operation",operation);
            if (target != null) identity.put("templateId",target.toString());
            identity.set("request",value);
            return new TemplateRequest(value.deepCopy(),WeaverCanonicalJson.digest(identity));
        } catch (IllegalArgumentException | PublicationException invalid) {
            throw new TemplateException(TemplateException.Kind.INVALID_REQUEST);
        }
    }
    public long revision() { return value.path("expectedRevision").longValue(); }
    public PublicationRequest publication(UUID templateId, JsonNode draft) {
        ObjectNode source = ((ObjectNode)draft).deepCopy();
        source.put("kind","declarative");
        source.set("runtimeId",value.get("runtimeId")); source.set("catalogDigest",value.get("catalogDigest"));
        ObjectNode request = JsonNodeFactory.instance.objectNode();
        request.set("version",value.get("version")); request.set("source",source);
        // Reuse only data validation, not Agent publication or execution.
        return PublicationRequest.parse(templateId,WeaverCanonicalJson.serialize(request));
    }
}
