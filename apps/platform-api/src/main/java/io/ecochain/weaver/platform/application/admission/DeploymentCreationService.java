package io.ecochain.weaver.platform.application.admission;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import io.ecochain.weaver.platform.application.ControlPlaneService;
import io.ecochain.weaver.platform.application.ResourceNotFoundException;
import io.ecochain.weaver.platform.application.publication.*;
import io.ecochain.weaver.platform.application.remotemcp.RemoteMcpMountService;
import io.ecochain.weaver.platform.application.remotemcp.RemoteMcpServersValidator;
import io.ecochain.weaver.platform.application.security.Authorizer;
import io.ecochain.weaver.platform.application.security.IdentityProvider;
import io.ecochain.weaver.platform.domain.model.AgentVersion;
import io.ecochain.weaver.platform.domain.model.Deployment;
import io.ecochain.weaver.platform.domain.repository.AgentVersionRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import java.util.UUID;
import java.util.function.Supplier;
import static io.ecochain.weaver.platform.application.admission.DeploymentAdmissionException.Kind.*;

@Service
public class DeploymentCreationService {
    private final DeploymentAdmissions admissions;
    private final AgentVersionRepository versions;
    private final ControlPlaneService legacy;
    private final AgentHostGateway hosts;
    private final ManagedRuntimeAuthority authority;
    private final Authorizer authorizer;
    private final IdentityProvider identities;
    private final Supplier<UUID> ids;
    private final RemoteMcpMountService remoteMcp;
    private final RemoteMcpServersValidator remoteMcpValidator;

    /**
     * @param remoteMcp Extension 槽位读取；不可为 null
     * @param remoteMcpValidator mcpServers 校验；不可为 null
     */
    public DeploymentCreationService(DeploymentAdmissions admissions,AgentVersionRepository versions,ControlPlaneService legacy,
            AgentHostGateway hosts,ManagedRuntimeAuthority authority,
            Authorizer authorizer,IdentityProvider identities,Supplier<UUID> ids,
            RemoteMcpMountService remoteMcp,RemoteMcpServersValidator remoteMcpValidator) {
        this.admissions=admissions; this.versions=versions; this.legacy=legacy; this.hosts=hosts;
        this.authority=authority; this.authorizer=authorizer; this.identities=identities; this.ids=ids;
        this.remoteMcp=remoteMcp; this.remoteMcpValidator=remoteMcpValidator;
    }

    /** Field names the runtime's catalog and policy use; repeated in validation and matching. */
    private static final String POLICY_ID="policyId";
    private static final String POLICY_VERSION="policyVersion";
    private static final String TIMEOUT_MS="timeoutMs";
    private static final String MAX_OUTPUT_TOKENS="maxOutputTokens";
    private static final String COMPOSITION_ID="compositionId";
    private static final String RELEASE_DIGEST="runtimeReleaseDigest";
    private static final long MAX_POLICY_VALUE=9007199254740991L;

    /**
     * Everything one admission decision needs, so the decision itself stays a short method.
     */
    private record Admission(String principal,String key,String hash,String name,UUID versionId,UUID runtimeId,
                             JsonNode configuration,AgentVersion version,JsonNode manifest,String mcpServersJson) {}

    /**
     * 创建 Deployment；mcpServers 为 sibling，不得进入 exact-4 configuration
     *
     * @param mcpServers 可选 remote MCP 终值；null/缺省/[] = 不挂 remote
     */
    @Transactional(propagation=Propagation.NEVER)
    public DeploymentAdmissions.Created create(String name,UUID versionId,UUID runtimeId,JsonNode configuration,
                                               JsonNode mcpServers,String key) {
        authorizer.require("create","deployment","new");
        var version=versions.findById(versionId).orElseThrow(()->new ResourceNotFoundException("agent version"));
        JsonNode manifest=AgentAdmissionProtocol.readJson(version.manifestJson());
        String principal=identities.currentIdentity().subject();
        String mcpServersJson=normaliseMcpServers(versionId,mcpServers);
        boolean managed=isManaged(version,manifest);
        String hash=digest(name,versionId,runtimeId,configuration,mcpServers,managed,key);
        var replayed=replay(principal,key,hash);
        if(replayed.isPresent()) return new DeploymentAdmissions.Created(false,replayed.get());
        if(!managed) return createLegacy(name,versionId,runtimeId,configuration,mcpServersJson);
        // A malformed configuration is reported as such even when the key is also missing: the body
        // is wrong regardless of which header the caller forgot.
        requirePolicyConfiguration(configuration);
        requireIdempotencyKey(key,principal);
        var admission=new Admission(principal,key,hash,name,versionId,runtimeId,configuration,version,manifest,mcpServersJson);
        replayed=replay(principal,key,hash);
        if(replayed.isPresent()) return new DeploymentAdmissions.Created(false,replayed.get());
        return createAdmitted(admission);
    }

    /** remote MCP 终值归一化；非法输入按无效请求处理。 */
    private String normaliseMcpServers(UUID versionId,JsonNode mcpServers) {
        try {
            ArrayNode slots=remoteMcp.slotsForAdmission(versionId);
            ArrayNode normalized=remoteMcpValidator.validateAndNormalize(mcpServers,slots);
            return normalized.isEmpty()?null:normalized.toString();
        } catch(IllegalArgumentException invalid) {
            throw new DeploymentAdmissionException(INVALID_REQUEST);
        }
    }

    static boolean isManaged(AgentVersion version,JsonNode manifest) {
        return "weaver-agent-data".equalsIgnoreCase(version.artifactUri().getScheme())
                ||"agent-data".equals(manifest.path("kind").asText());
    }

    /** idempotency 摘要必须覆盖 sibling mcpServers，避免同键不同挂载配置被误重放。 */
    private String digest(String name,UUID versionId,UUID runtimeId,JsonNode configuration,JsonNode mcpServers,
                          boolean admitted,String key) {
        if(key==null) return null;
        ObjectNode request=JsonNodeFactory.instance.objectNode()
                .put("name",name).put("agentVersionId",versionId.toString()).put("runtimeId",runtimeId.toString());
        request.set("configuration",configuration);
        if(mcpServers!=null&&!mcpServers.isNull()&&!mcpServers.isMissingNode()) request.set("mcpServers",mcpServers);
        try {
            return WeaverCanonicalJson.digest(request);
        } catch(IllegalArgumentException invalid) {
            if(admitted) throw new DeploymentAdmissionException(INVALID_REQUEST);
            return null;
        }
    }

    private java.util.Optional<Deployment> replay(String principal,String key,String hash) {
        return key==null?java.util.Optional.empty():admissions.replay(principal,key,hash);
    }

    private DeploymentAdmissions.Created createLegacy(String name,UUID versionId,UUID runtimeId,JsonNode configuration,
                                                      String mcpServersJson) {
        // Legacy Pi/ops (no agent_publication): allow mcpServers when Extension
        // remoteMcpSlots exist and RemoteMcpServersValidator already normalized
        // (secretRef/schema remain fail-closed above). Persist via companion row.
        return new DeploymentAdmissions.Created(true,
                legacy.createDeployment(name,versionId,runtimeId,configuration,mcpServersJson));
    }

    /**
     * Admitted paths are keyed by this value, so an absent header would only fail later as a
     * rejected insert. Naming it here turns an opaque invalid request into an actionable one.
     */
    void requireIdempotencyKey(String key,String principal) {
        if(key==null||key.isBlank()) throw new DeploymentAdmissionException(IDEMPOTENCY_KEY_REQUIRED);
        try {
            PublicationRequest.text(TextNode.valueOf(key),255);
            PublicationRequest.text(TextNode.valueOf(principal),255);
        } catch(IllegalArgumentException invalid) { throw new DeploymentAdmissionException(INVALID_REQUEST); }
    }

    /** Declarative admission: the host must approve the artifact and the policy before anything runs. */
    private DeploymentAdmissions.Created createAdmitted(Admission admission) {
        var source=requireOwnSource(admission);
        JsonNode artifact=JsonNodeFactory.instance.objectNode()
                .put("uri",admission.version().artifactUri().toString())
                .put("digest",admission.version().digest()).set("manifest",admission.manifest());
        UUID revisionId=ids.get();
        try {
            var binding=authority.authority(admission.runtimeId());
            if(!source.lineageId().equals(binding.lineageId())) throw new DeploymentAdmissionException(SOURCE_MISMATCH);
            JsonNode catalog=AgentAdmissionProtocol.catalog(hosts.catalog(admission.runtimeId()),admission.runtimeId(),
                    binding.lineageId(),binding.codeDigests());
            // A code release can be reauthorized in place. The full live descriptor, tools,
            // policy and lineage are checked below without mutating publication history.
            if(!source.catalogDigest().equals(catalog.path("catalogDigest").asText())
                    && !WeaverCanonicalJson.parse(source.canonical()).has("codeArtifact"))
                throw new DeploymentAdmissionException(CATALOG_STALE);
            JsonNode approval=findApproval(catalog,admission.manifest());
            AgentAdmissionProtocol.approvedArtifact(artifact,source.canonical(),approval);
            if(!policyAllowed(approval,admission.configuration()))
                throw new DeploymentAdmissionException(POLICY_NOT_APPROVED);
            var bundle=admissionBundle(admission,revisionId,source,binding,artifact);
            return admissions.create(admission.principal(),admission.key(),admission.hash(),admission.name(),
                    admission.versionId(),admission.runtimeId(),revisionId,binding.endpoint().toString(),bundle,
                    admission.mcpServersJson());
        } catch(AgentAdmissionException|DeploymentAdmissionException|IllegalArgumentException failure) {
            var replayed=admissions.replay(admission.principal(),admission.key(),admission.hash());
            if(replayed.isPresent()) return new DeploymentAdmissions.Created(false,replayed.get());
            throw translate(failure);
        }
    }

    /** The publication this version came from must belong to the runtime being deployed to. */
    private DeploymentAdmissions.Source requireOwnSource(Admission admission) {
        var source=admissions.source(admission.versionId());
        if(!source.runtimeId().equals(admission.runtimeId())||!source.digest().equals(admission.version().digest()))
            throw new DeploymentAdmissionException(SOURCE_MISMATCH);
        return source;
    }

    /** Host failures become their own problem codes; anything else is an invalid request. */
    static DeploymentAdmissionException translate(RuntimeException failure) {
        if(failure instanceof DeploymentAdmissionException controlled) return controlled;
        if(failure instanceof AgentAdmissionException host) return new DeploymentAdmissionException(
                host.kind()==AgentAdmissionException.Kind.NOT_APPROVED?HOST_NOT_APPROVED:HOST_UNAVAILABLE);
        return new DeploymentAdmissionException(INVALID_REQUEST);
    }

    /** The declared policy must be one the host published, and inside its limits. */
    static void requirePolicyConfiguration(JsonNode configuration) {
        try {
            AgentAdmissionProtocol.fields(configuration,POLICY_ID,POLICY_VERSION,TIMEOUT_MS,MAX_OUTPUT_TOKENS);
            if(!configuration.path(POLICY_ID).isTextual()
                    ||!configuration.path(POLICY_ID).asText().matches("[a-zA-Z0-9][a-zA-Z0-9._:@/-]{0,127}"))
                throw new IllegalArgumentException();
            for(String field:java.util.List.of(POLICY_VERSION,TIMEOUT_MS,MAX_OUTPUT_TOKENS)) {
                JsonNode value=configuration.path(field);
                if(!value.isIntegralNumber()||!value.canConvertToLong()
                        ||value.longValue()<1||value.longValue()>MAX_POLICY_VALUE) throw new IllegalArgumentException();
            }
        } catch(IllegalArgumentException invalid) { throw new DeploymentAdmissionException(INVALID_REQUEST); }
    }

    /** The composition the host advertised for this manifest, or a source mismatch. */
    static JsonNode findApproval(JsonNode catalog,JsonNode manifest) {
        for(JsonNode composition:catalog.path("compositions")) {
            if(composition.path(RELEASE_DIGEST).equals(manifest.path(RELEASE_DIGEST))
                    &&composition.path(COMPOSITION_ID).equals(manifest.path(COMPOSITION_ID))) return composition;
        }
        throw new DeploymentAdmissionException(SOURCE_MISMATCH);
    }

    static boolean policyAllowed(JsonNode approval,JsonNode configuration) {
        for(JsonNode policy:approval.path("policies")) {
            if(policyMatches(policy,configuration)) return true;
        }
        return false;
    }

    static boolean policyMatches(JsonNode policy,JsonNode configuration) {
        return policy.path(POLICY_ID).equals(configuration.path(POLICY_ID))
                &&policy.path(POLICY_VERSION).asLong()==configuration.path(POLICY_VERSION).asLong()
                &&withinLimit(configuration,TIMEOUT_MS,policy.path(TIMEOUT_MS).asLong())
                &&withinLimit(configuration,MAX_OUTPUT_TOKENS,policy.path(MAX_OUTPUT_TOKENS).asLong());
    }

    static boolean withinLimit(JsonNode configuration,String field,long limit) {
        JsonNode value=configuration.path(field);
        return value.isIntegralNumber()&&value.asLong()>0&&value.asLong()<=limit;
    }

    ObjectNode admissionBundle(Admission admission,UUID revisionId,DeploymentAdmissions.Source source,
            ManagedRuntimeAuthority.Binding binding,JsonNode artifact) {
        ObjectNode bundle=JsonNodeFactory.instance.objectNode().put("schemaVersion",1)
                .put("runtimeId",admission.runtimeId().toString())
                .put("deploymentRevisionId",revisionId.toString())
                .put("agentVersionId",admission.versionId().toString())
                .put("artifactDocumentCanonical",source.canonical())
                .put(RELEASE_DIGEST,admission.manifest().path(RELEASE_DIGEST).asText())
                .put(COMPOSITION_ID,admission.manifest().path(COMPOSITION_ID).asText())
                .put("expectedHostStateLineageId",binding.lineageId().toString());
        bundle.set("artifact",artifact);
        bundle.set("policy",admission.configuration().deepCopy());
        bundle.put("requestDigest",WeaverCanonicalJson.digest(bundle));
        AgentAdmissionProtocol.bundle(WeaverCanonicalJson.serialize(bundle),admission.runtimeId(),
                binding.lineageId(),binding.codeDigests());
        return bundle;
    }
    public DeploymentAdmissions.View view(UUID id) { authorizer.require("read","deployment",id.toString()); return admissions.view(id); }
    public DeploymentAdmissions.View retry(UUID id) { authorizer.require("update","deployment",id.toString()); return admissions.retry(id); }
}
