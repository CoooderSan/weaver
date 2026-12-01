package io.ecochain.weaver.platform.application.template;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.TextNode;
import io.ecochain.weaver.platform.application.ResourceNotFoundException;
import io.ecochain.weaver.platform.application.publication.*;
import io.ecochain.weaver.platform.application.security.Authorizer;
import io.ecochain.weaver.platform.application.security.IdentityProvider;
import io.ecochain.weaver.platform.domain.repository.PlatformRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.util.Map;
import java.util.UUID;

@Service
public class TemplateService {
    private final TemplateRepository templates;
    private final AgentHostGateway hosts;
    private final PlatformRepository platform;
    private final Authorizer authorizer;
    private final IdentityProvider identities;
    public TemplateService(TemplateRepository templates,AgentHostGateway hosts,PlatformRepository platform,
                           Authorizer authorizer,IdentityProvider identities) {
        this.templates=templates; this.hosts=hosts; this.platform=platform; this.authorizer=authorizer; this.identities=identities;
    }
    private void authorize(String action,UUID id) { authorizer.require(action,"agent-template",id==null?"*":id.toString()); }
    public JsonNode list(Map<String,String> params) { authorize("read",null); return templates.list(TemplatePageQuery.parse("templates",params)); }
    public JsonNode get(UUID id) { authorize("read",id); return templates.get(id); }
    public JsonNode versions(UUID id,Map<String,String> params) {
        authorize("read",id); return templates.versions(id,TemplatePageQuery.parse("template-versions:"+id,params));
    }
    public JsonNode version(UUID id,UUID versionId) { authorize("read",id); return templates.version(id,versionId); }

    @Transactional(propagation=Propagation.NEVER)
    public TemplateRepository.Result write(UUID id,String operation,String key,String body) {
        authorize("write",id);
        String principal;
        try {
            PublicationRequest.text(TextNode.valueOf(key),255);
            principal=PublicationRequest.text(TextNode.valueOf(identities.currentIdentity().subject()),255);
        } catch(IllegalArgumentException invalid) { throw new TemplateException(TemplateException.Kind.INVALID_REQUEST); }
        TemplateRequest request=TemplateRequest.parse(id,operation,body);
        var replay=templates.replay(principal,operation,key,request.hash());
        if(replay.isPresent()) return new TemplateRepository.Result(false,replay.get());
        PublicationRequest.Approved approved=null;
        if(operation.equals("template.publish")) {
            try {
                JsonNode draft=templates.get(id);
                if(draft.path("draftRevision").longValue()!=request.revision()) throw new TemplateException(TemplateException.Kind.REVISION_CONFLICT);
                var publication=request.publication(id,draft.get("draft"));
                platform.findRuntime(publication.runtimeId()).orElseThrow(()->new ResourceNotFoundException("runtime"));
                approved=publication.approve(hosts.catalog(publication.runtimeId()));
            } catch(AgentAdmissionException | PublicationException | TemplateException | ResourceNotFoundException failure) {
                replay=templates.replay(principal,operation,key,request.hash());
                if(replay.isPresent()) return new TemplateRepository.Result(false,replay.get());
                if(failure instanceof TemplateException t) throw t;
                if(failure instanceof ResourceNotFoundException r) throw r;
                if(failure instanceof PublicationException p)
                    throw new TemplateException(p.kind()==PublicationException.Kind.CATALOG_STALE
                            ?TemplateException.Kind.CATALOG_STALE:TemplateException.Kind.SOURCE_NOT_APPROVED);
                throw new TemplateException(((AgentAdmissionException)failure).kind()==AgentAdmissionException.Kind.NOT_APPROVED
                        ?TemplateException.Kind.HOST_NOT_APPROVED:TemplateException.Kind.HOST_UNAVAILABLE);
            }
        }
        try { return templates.write(principal,operation,key,id,request,approved); }
        catch(IllegalArgumentException invalid) { throw new TemplateException(TemplateException.Kind.INVALID_REQUEST); }
    }
}
