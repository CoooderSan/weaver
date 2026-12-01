package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.ecochain.weaver.platform.application.ResourceNotFoundException;
import io.ecochain.weaver.platform.application.publication.*;
import io.ecochain.weaver.platform.application.template.*;
import io.ecochain.weaver.platform.domain.repository.AuditRepository;
import io.ecochain.weaver.platform.infrastructure.persistence.mapper.TemplateMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

@Repository
public class MyBatisTemplateRepository implements TemplateRepository {
    private static final int PAGE_BUDGET_BYTES=1_048_576;
    private final TemplateMapper mapper;
    private final AuditRepository audits;
    private final Clock clock;
    private final Supplier<UUID> ids;
    public MyBatisTemplateRepository(TemplateMapper mapper,AuditRepository audits,Clock clock,Supplier<UUID> ids) {
        this.mapper=mapper; this.audits=audits; this.clock=clock; this.ids=ids;
    }
    public Optional<JsonNode> replay(String principal,String operation,String key,String hash) {
        var command=mapper.command(principal,operation,key);
        if(command==null) return Optional.empty();
        if(!command.requestHash().equals(hash)) throw new TemplateException(TemplateException.Kind.IDEMPOTENCY_CONFLICT);
        try {
            var value=WeaverCanonicalJson.parse(command.responseCanonical());
            if(!operation.equals(command.operation())) throw integrity();
            if(operation.equals("template.publish")) {
                var version=mapper.version(command.templateId(),command.versionId());
                if(version==null || !value.equals(versionResponse(version))) throw integrity();
            } else {
                if(command.versionId()!=null || !value.path("id").asText().equals(command.templateId().toString())) throw integrity();
                AgentAdmissionProtocol.fields(value,"id","name","description","draftRevision","draft","createdAt","updatedAt");
                validateSnapshot(value);
                java.time.Instant.parse(value.path("updatedAt").asText());
            }
            return Optional.of(value);
        }
        catch(RuntimeException corrupt) { throw integrity(); }
    }
    public JsonNode get(UUID id) { return response(required(id)); }
    public JsonNode version(UUID templateId,UUID id) {
        required(templateId);
        var version=mapper.version(templateId,id);
        if(version==null) throw new ResourceNotFoundException("agent-template-version");
        return versionResponse(version);
    }
    public JsonNode list(TemplatePageQuery query) {
        var rows=mapper.list(query.at(),query.id(),query.limit()+1,PAGE_BUDGET_BYTES);
        ObjectNode page=JsonNodeFactory.instance.objectNode();
        var items=page.putArray("items");
        int bytes=1024;
        for(var row:rows) {
            var value=response(row);
            int size=WeaverCanonicalJson.serialize(value).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if(!items.isEmpty() && (items.size()==query.limit() || bytes+size>PAGE_BUDGET_BYTES)) break;
            items.add(value); bytes+=size;
        }
        page.putNull("nextCursor");
        if(!items.isEmpty()) {
            var last=rows.get(items.size()-1);
            if(rows.size()>items.size() || mapper.moreDrafts(last.createdAt(),last.id()))
                page.put("nextCursor",query.next(last.createdAt(),last.id()));
        }
        return page;
    }
    public JsonNode versions(UUID templateId,TemplatePageQuery query) {
        required(templateId);
        var rows=mapper.versions(templateId,query.at(),query.id(),query.limit()+1,PAGE_BUDGET_BYTES);
        ObjectNode page=JsonNodeFactory.instance.objectNode();
        var items=page.putArray("items");
        int bytes=1024;
        for(var row:rows) {
            var value=versionResponse(row);
            int size=row.responseCanonical().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if(!items.isEmpty() && (items.size()==query.limit() || bytes+size>PAGE_BUDGET_BYTES)) break;
            items.add(value); bytes+=size;
        }
        page.putNull("nextCursor");
        if(!items.isEmpty()) {
            var last=rows.get(items.size()-1);
            if(rows.size()>items.size() || mapper.moreVersions(templateId,last.createdAt(),last.id()))
                page.put("nextCursor",query.next(last.createdAt(),last.id()));
        }
        return page;
    }
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public Result write(String principal,String operation,String key,UUID templateId,TemplateRequest request,
                        PublicationRequest.Approved approved) {
        UUID resultId=ids.get();
        if(mapper.claim(principal,operation,key,request.hash(),resultId)==0)
            return new Result(false,replay(principal,operation,key,request.hash()).orElseThrow(MyBatisTemplateRepository::integrity));
        OffsetDateTime now=OffsetDateTime.now(clock).truncatedTo(ChronoUnit.MILLIS);
        JsonNode value=request.value();
        JsonNode response;
        UUID versionId=null;
        if(operation.equals("template.create")) {
            templateId=ids.get();
            var row=new TemplateMapper.Draft(templateId,value.path("name").asText(),value.path("description").asText(),1,
                    WeaverCanonicalJson.serialize(value.get("draft")),now,now);
            if(mapper.insert(row)!=1) throw integrity();
            response=response(row);
        } else {
            var original=mapper.lock(templateId);
            if(original==null) throw new ResourceNotFoundException("agent-template");
            if(original.draftRevision()!=request.revision()) throw new TemplateException(TemplateException.Kind.REVISION_CONFLICT);
            if(operation.equals("template.save")) {
                if(original.draftRevision()==9007199254740991L) throw new TemplateException(TemplateException.Kind.REVISION_CONFLICT);
                var row=new TemplateMapper.Draft(templateId,value.path("name").asText(),value.path("description").asText(),
                        original.draftRevision()+1,WeaverCanonicalJson.serialize(value.get("draft")),original.createdAt(),now);
                if(mapper.save(row)!=1) throw new TemplateException(TemplateException.Kind.REVISION_CONFLICT);
                response=response(row);
            } else {
                if(approved==null) throw integrity();
                versionId=ids.get();
                ObjectNode snapshot=response(original);
                snapshot.remove("updatedAt");
                snapshot.put("id",versionId.toString()).put("templateId",templateId.toString())
                        .put("version",value.path("version").asText()).put("createdAt",now.toInstant().toString())
                        .put("digest",approved.artifact().path("digest").asText())
                        .put("runtimeId",value.path("runtimeId").asText()).put("catalogDigest",approved.catalogDigest())
                        .put("hostStateLineageId",approved.lineageId().toString());
                // Revision recheck binds the exact previously validated declaration, not a later draft.
                var document=WeaverCanonicalJson.parse(approved.canonical());
                ObjectNode expected=((ObjectNode)snapshot.path("draft").get("definition")).deepCopy();
                expected.put("schemaVersion",1).put("kind","agent-data");
                expected.set("compositionId",snapshot.path("draft").get("compositionId"));
                expected.set("runtimeReleaseDigest",snapshot.path("draft").get("runtimeReleaseDigest"));
                if(!WeaverCanonicalJson.serialize(expected).equals(WeaverCanonicalJson.serialize(document))) throw integrity();
                var row=new TemplateMapper.Version(versionId,templateId,value.path("version").asText(),
                        WeaverCanonicalJson.serialize(snapshot),approved.canonical(),approved.artifact().path("digest").asText(),
                        AgentAdmissionProtocol.uuid(value.get("runtimeId")),now);
                if(mapper.publish(row)!=1) throw new TemplateException(TemplateException.Kind.VERSION_CONFLICT);
                response=versionResponse(row);
            }
        }
        if(mapper.result(resultId,templateId,versionId,operation,WeaverCanonicalJson.serialize(response))!=1) throw integrity();
        audits.append(ids.get(),principal,operation,"agent-template",templateId.toString(),"{}",now.toInstant());
        return new Result(true,response);
    }
    private TemplateMapper.Draft required(UUID id) {
        var row=mapper.draft(id);
        if(row==null) throw new ResourceNotFoundException("agent-template");
        return row;
    }
    private static ObjectNode response(TemplateMapper.Draft row) {
        ObjectNode value=JsonNodeFactory.instance.objectNode().put("id",row.id().toString()).put("name",row.name())
                .put("description",row.description()).put("draftRevision",row.draftRevision())
                .put("createdAt",row.createdAt().toInstant().toString()).put("updatedAt",row.updatedAt().toInstant().toString());
        try { value.set("draft",WeaverCanonicalJson.parse(row.draftCanonical())); }
        catch(RuntimeException failure) { throw integrity(); }
        validateSnapshot(value);
        return value;
    }
    private static JsonNode versionResponse(TemplateMapper.Version version) {
        try {
            var value=WeaverCanonicalJson.parse(version.responseCanonical());
            AgentAdmissionProtocol.fields(value,"id","templateId","version","name","description","draftRevision","draft",
                    "digest","runtimeId","catalogDigest","hostStateLineageId","createdAt");
            validateSnapshot(value);
            PublicationRequest.text(value.get("version"),100);
            AgentAdmissionProtocol.uuid(value.get("hostStateLineageId"));
            AgentAdmissionProtocol.digest(value.path("catalogDigest").asText());
            var document=WeaverCanonicalJson.parse(version.documentCanonical());
            if(!WeaverCanonicalJson.digest(document).equals(version.digest())
                    || !value.path("digest").asText().equals(version.digest())
                    || !value.path("id").asText().equals(version.id().toString())
                    || !value.path("templateId").asText().equals(version.templateId().toString())
                    || !value.path("version").asText().equals(version.version())
                    || !value.path("runtimeId").asText().equals(version.runtimeId().toString())
                    || !value.path("createdAt").asText().equals(version.createdAt().toInstant().toString())
                    || !value.path("draft").path("definition").isObject()) throw integrity();
            ObjectNode expected=((ObjectNode)value.path("draft").path("definition")).deepCopy();
            expected.put("schemaVersion",1).put("kind","agent-data");
            expected.set("compositionId",value.path("draft").get("compositionId"));
            expected.set("runtimeReleaseDigest",value.path("draft").get("runtimeReleaseDigest"));
            if(!WeaverCanonicalJson.serialize(expected).equals(WeaverCanonicalJson.serialize(document))) throw integrity();
            return value;
        } catch(RuntimeException failure) { throw integrity(); }
    }
    private static void validateSnapshot(JsonNode value) {
        try {
            ObjectNode request=JsonNodeFactory.instance.objectNode();
            request.set("name",value.get("name")); request.set("description",value.get("description"));
            request.set("draft",value.get("draft")); request.set("expectedRevision",value.get("draftRevision"));
            TemplateRequest.parse(null,"template.save",WeaverCanonicalJson.serialize(request));
            AgentAdmissionProtocol.uuid(value.get("id"));
            java.time.Instant.parse(value.path("createdAt").asText());
        } catch(RuntimeException failure) { throw integrity(); }
    }
    private static TemplateException integrity() { return new TemplateException(TemplateException.Kind.STATE_INTEGRITY); }
}
