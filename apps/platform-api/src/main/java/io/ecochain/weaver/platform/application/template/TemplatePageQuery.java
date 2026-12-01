package io.ecochain.weaver.platform.application.template;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.ecochain.weaver.platform.application.publication.AgentAdmissionProtocol;
import io.ecochain.weaver.platform.application.publication.WeaverCanonicalJson;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Keyset cursors are collection-bound, not credentials or snapshots. */
public record TemplatePageQuery(String scope,int limit,OffsetDateTime at,UUID id) {
    public static TemplatePageQuery parse(String scope,Map<String,String> params) {
        try {
            if (!Set.of("cursor","limit").containsAll(params.keySet())) throw new IllegalArgumentException();
            String raw = params.getOrDefault("limit","25");
            if (!raw.matches("[0-9]{1,3}")) throw new IllegalArgumentException();
            int limit = Integer.parseInt(raw);
            if (limit<1 || limit>100) throw new IllegalArgumentException();
            String cursor = params.get("cursor");
            if (cursor==null) return new TemplatePageQuery(scope,limit,null,null);
            if (cursor.length()>2048 || !cursor.matches("[A-Za-z0-9_-]+")) throw new IllegalArgumentException();
            var value = AgentAdmissionProtocol.fields(AgentAdmissionProtocol.readJson(
                    new String(Base64.getUrlDecoder().decode(cursor),StandardCharsets.UTF_8)),"v","scope","at","id");
            if (!value.path("v").isIntegralNumber() || value.path("v").longValue()!=1 || !value.path("scope").asText().equals(scope))
                throw new IllegalArgumentException();
            OffsetDateTime at = OffsetDateTime.parse(AgentAdmissionProtocol.string(value.get("at"),40));
            if (at.getYear()<1 || at.getYear()>9999) throw new IllegalArgumentException();
            return new TemplatePageQuery(scope,limit,at,AgentAdmissionProtocol.uuid(value.get("id")));
        } catch (IllegalArgumentException | java.time.DateTimeException invalid) {
            throw new TemplateException(TemplateException.Kind.INVALID_REQUEST);
        }
    }
    public String next(OffsetDateTime at,UUID id) {
        var value = JsonNodeFactory.instance.objectNode().put("v",1).put("scope",scope).put("at",at.toString()).put("id",id.toString());
        return Base64.getUrlEncoder().withoutPadding().encodeToString(WeaverCanonicalJson.serialize(value).getBytes(StandardCharsets.UTF_8));
    }
}
