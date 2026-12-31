package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import com.fasterxml.jackson.databind.JsonNode;
import io.ecochain.weaver.platform.application.ResourceNotFoundException;
import io.ecochain.weaver.platform.application.admission.*;
import io.ecochain.weaver.platform.application.publication.*;
import io.ecochain.weaver.platform.application.runtime.RuntimeAdmissionGate;
import io.ecochain.weaver.platform.domain.model.Deployment;
import io.ecochain.weaver.platform.domain.repository.AuditRepository;
import io.ecochain.weaver.platform.domain.repository.PlatformRepository;
import io.ecochain.weaver.platform.infrastructure.persistence.mapper.DeploymentAdmissionMapper;
import io.ecochain.weaver.platform.infrastructure.persistence.mapper.PublicationCommandMapper;
import org.springframework.stereotype.Repository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.*;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import static io.ecochain.weaver.platform.application.admission.DeploymentAdmissionException.Kind.*;

@Repository
public class MyBatisDeploymentAdmissions implements DeploymentAdmissions {
    private final DeploymentAdmissionMapper mapper;
    private final PublicationCommandMapper publications;
    private final PlatformRepository platform;
    private final AuditRepository audits;
    private final ManagedRuntimeAuthority authority;
    private final RuntimeAdmissionGate runtimeAdmission;
    private final Clock clock;
    private final Supplier<UUID> ids;
    public MyBatisDeploymentAdmissions(DeploymentAdmissionMapper mapper, PublicationCommandMapper publications,
            PlatformRepository platform, AuditRepository audits, ManagedRuntimeAuthority authority,
            Clock clock,Supplier<UUID> ids) {
        this(mapper, publications, platform, audits, authority,
                ignored -> RuntimeAdmissionGate.State.OPEN, clock, ids);
    }

    @Autowired
    public MyBatisDeploymentAdmissions(DeploymentAdmissionMapper mapper, PublicationCommandMapper publications,
            PlatformRepository platform, AuditRepository audits, ManagedRuntimeAuthority authority,
            RuntimeAdmissionGate runtimeAdmission,
            Clock clock,Supplier<UUID> ids) {
        this.mapper=mapper; this.publications=publications; this.platform=platform; this.audits=audits;
        this.authority=authority; this.runtimeAdmission=runtimeAdmission;
        this.clock=clock; this.ids=ids;
    }
    @Override public Source source(UUID versionId) {
        var value=publications.stored(versionId);
        if(value==null) throw new DeploymentAdmissionException(SOURCE_MISMATCH);
        return new Source(value.documentCanonical(),value.artifactDigest(),value.runtimeId(),value.catalogDigest(),
                value.hostStateLineageId(),value.runtimeInstalledAgentId(),value.sourceKind());
    }
    @Override public Optional<Deployment> replay(String principal,String key,String hash) {
        var command=mapper.command(principal,key);
        if(command==null) return Optional.empty();
        if(hash==null||!command.requestHash().equals(hash)) throw new DeploymentAdmissionException(IDEMPOTENCY_CONFLICT);
        var deployment=mapper.deployment(command.resultId());
        if(deployment==null) throw new DeploymentAdmissionException(STATE_INTEGRITY);
        var state=mapper.state(command.resultId());
        if(state==null)
            throw new DeploymentAdmissionException(STATE_INTEGRITY);
        return Optional.of(new Deployment(deployment.id(),deployment.name(),deployment.activeRevisionId(),deployment.createdAt().toInstant()));
    }
    @Override @Transactional(isolation=Isolation.READ_COMMITTED)
    public Created create(String principal,String key,String hash,String name,UUID versionId,UUID runtimeId,
                          UUID revisionId,String endpoint,JsonNode bundle,String mcpServersJson) {
        UUID id=ids.get();
        if(mapper.insertCommand(principal,key,hash,id)==0)
            return new Created(false,replay(principal,key,hash).orElseThrow(()->new DeploymentAdmissionException(STATE_INTEGRITY)));
        if(!endpoint.equals(mapper.lockEndpoint(runtimeId))) throw new DeploymentAdmissionException(HOST_NOT_APPROVED);
        verifyAuthority(runtimeId,endpoint,WeaverCanonicalJson.serialize(bundle));
        if(!revisionId.toString().equals(bundle.path("deploymentRevisionId").asText())
                ||!versionId.toString().equals(bundle.path("agentVersionId").asText()))
            throw new DeploymentAdmissionException(STATE_INTEGRITY);
        Instant now=Instant.now(clock);
        Deployment deployment=platform.createDeployment(id,revisionId,name,versionId,runtimeId,
                WeaverCanonicalJson.serialize(bundle.get("policy")),mcpServersJson,now);
        if(mapper.insertBundle(revisionId,id,versionId,runtimeId,endpoint,WeaverCanonicalJson.serialize(bundle),bundle.path("requestDigest").asText())!=1
                ||mapper.insertJob(revisionId)!=1) throw new DeploymentAdmissionException(STATE_INTEGRITY);
        audits.append(ids.get(),principal,"deployment.created","deployment",id.toString(),"{}",now);
        return new Created(true,deployment);
    }
    @Override public View view(UUID deploymentId) {
        var state=mapper.state(deploymentId);
        if(state==null) {
            throw new ResourceNotFoundException("managed deployment admission");
        }
        Receipt receipt=null;
        if(state.receiptCanonical()!=null) {
            try {
                JsonNode bundle=verifiedStoredBundle(state.runtimeId(),state.bundleCanonical());
                JsonNode value=AgentAdmissionProtocol.receipt(AgentAdmissionProtocol.readJson(state.receiptCanonical()),bundle);
                receipt=new Receipt(value.path("requestDigest").asText(),UUID.fromString(value.path("hostStateLineageId").asText()),
                        Instant.parse(value.path("admittedAt").asText()));
            } catch(RuntimeException invalid) { throw new DeploymentAdmissionException(STATE_INTEGRITY); }
        }
        return new View(state.deploymentId(),state.revisionId(),state.agentVersionId(),state.runtimeId(),state.requestDigest(),
                "host-receipt",state.status().toLowerCase(java.util.Locale.ROOT),state.attemptCount(),state.reasonCode(),
                state.observedAt()==null?null:state.observedAt().toInstant(),receipt);
    }
    @Override @Transactional public View retry(UUID deploymentId) {
        view(deploymentId); mapper.retry(deploymentId); return view(deploymentId);
    }
    @Override @Transactional public Optional<Work> claim(UUID owner,int seconds) {
        if(seconds<1||seconds>300) throw new IllegalArgumentException("Invalid admission lease");
        return Optional.ofNullable(mapper.claim(owner,seconds));
    }
    @Override @Transactional public boolean ready(Work work,JsonNode receipt) {
        JsonNode bundle=verifyAuthority(work.runtimeId(),work.endpoint(),work.canonical());
        requireMountedTools(bundle, mapper.frozenServers(work.revisionId()));
        try { AgentAdmissionProtocol.receipt(receipt,bundle); }
        catch(IllegalArgumentException invalid) { throw new DeploymentAdmissionException(STATE_INTEGRITY); }
        return mapper.finish(work,"READY",null,WeaverCanonicalJson.serialize(receipt),null)==1;
    }
    @Override @Transactional public boolean failed(Work work,String status,String code,Integer delay) {
        if(!java.util.Set.of("UNKNOWN","REJECTED").contains(status)
                ||!java.util.Set.of("host-unavailable","host-not-approved","host-rejected","host-conflict","host-invalid-response","state-integrity","attempts-exhausted").contains(code)
                ||delay!=null&&(delay<1||delay>300)) throw new IllegalArgumentException("Invalid admission outcome");
        return mapper.finish(work,status,code,null,delay)==1;
    }
    @Override @Transactional(propagation=Propagation.MANDATORY)
    public Optional<UUID> replayRun(UUID deploymentId,String input,String scope,String key) {
        mapper.lockRunKey(scope+"\n"+key);
        var replay=mapper.run(scope,key,input);
        if(replay==null) return Optional.empty();
        if(!replay.deploymentId().equals(deploymentId)||!replay.sameInput()) throw new IdempotencyConflictException();
        return Optional.of(replay.id());
    }
    @Override @Transactional(propagation=Propagation.MANDATORY)
    public UUID selectForRun(UUID deploymentId) {
        if(mapper.lockDeployment(deploymentId)==null) throw new ResourceNotFoundException("deployment");
        var identity=mapper.selectedRevision(deploymentId);
        if(identity==null) throw new DeploymentAdmissionException(NOT_READY);
        if(!runtimeAdmission.isOpen(identity.runtimeId())) throw new DeploymentAdmissionException(NOT_READY);
        UUID selected=identity.revisionId();
        var state=mapper.state(deploymentId);
        if(Boolean.TRUE.equals(mapper.managed(selected))||state!=null) {
            if(state==null||!selected.equals(state.revisionId())||!"READY".equals(mapper.lockStatus(selected)))
                throw new DeploymentAdmissionException(NOT_READY);
            state=mapper.state(deploymentId);
            JsonNode bundle=verifyAuthority(state.runtimeId(),state.endpoint(),state.bundleCanonical());
            requireMountedTools(bundle, mapper.frozenServers(selected));
            try { AgentAdmissionProtocol.receipt(AgentAdmissionProtocol.readJson(state.receiptCanonical()),bundle); }
            catch(RuntimeException invalid) { throw new DeploymentAdmissionException(STATE_INTEGRITY); }
        }
        return selected;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public LockedRevision lockRevisionForDeniedAudit(UUID deploymentId) {
        if (mapper.lockDeployment(deploymentId) == null) {
            throw new ResourceNotFoundException("deployment");
        }
        var identity = mapper.selectedRevision(deploymentId);
        if (identity == null) {
            throw new ResourceNotFoundException("deployment");
        }
        return new LockedRevision(identity.revisionId(), identity.agentVersionId(), identity.runtimeId());
    }


    private static void requireMountedTools(JsonNode bundle, String servers) {
        JsonNode document = WeaverCanonicalJson.parse(bundle.path("artifactDocumentCanonical").asText());
        if (!document.has("codeArtifact")) return;
        var providers = new java.util.HashMap<String,Integer>();
        if (servers != null) {
            for (JsonNode server : AgentAdmissionProtocol.readJson(servers)) {
                for (JsonNode tool : server.path("toolAllowlist")) {
                    providers.merge("mcp__" + server.path("id").asText() + "__" + tool.asText(), 1, Integer::sum);
                }
            }
        }
        for (JsonNode tool : document.path("tools")) {
            String name = tool.asText();
            if (name.startsWith("mcp__") && providers.getOrDefault(name, 0) != 1)
                throw new DeploymentAdmissionException(HOST_NOT_APPROVED);
        }
    }

    private JsonNode verifyAuthority(UUID runtimeId,String endpoint,String canonical) {
        JsonNode bundle=verifiedStoredBundle(runtimeId,canonical);
        try {
            var binding=authority.authority(runtimeId);
            if(!endpoint.equals(binding.endpoint().toString())
                    ||!bundle.path("expectedHostStateLineageId").asText().equals(binding.lineageId().toString())
                    ||!binding.codeDigests().contains(bundle.path("runtimeReleaseDigest").asText())) throw new IllegalArgumentException();
            binding.requireCurrentApproval(runtimeId, bundle);
            return bundle;
        } catch(AgentAdmissionException failure) {
            throw new DeploymentAdmissionException(failure.kind() == AgentAdmissionException.Kind.UNAVAILABLE
                    ? HOST_UNAVAILABLE : HOST_NOT_APPROVED);
        } catch(RuntimeException invalid) { throw new DeploymentAdmissionException(HOST_NOT_APPROVED); }
    }
    private JsonNode verifiedStoredBundle(UUID runtimeId,String canonical) {
        try {
            JsonNode value=WeaverCanonicalJson.parse(canonical);
            return AgentAdmissionProtocol.bundle(canonical,runtimeId,
                    AgentAdmissionProtocol.uuid(value.get("expectedHostStateLineageId")),
                    java.util.Set.of(AgentAdmissionProtocol.digest(value.path("runtimeReleaseDigest").asText())));
        } catch(RuntimeException invalid) { throw new DeploymentAdmissionException(STATE_INTEGRITY); }
    }
}
