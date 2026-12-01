package io.ecochain.weaver.platform.application;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import io.ecochain.weaver.platform.application.remotemcp.RemoteMcpMountService;
import io.ecochain.weaver.platform.application.security.Authorizer;
import io.ecochain.weaver.platform.domain.model.AgentDefinition;
import io.ecochain.weaver.platform.domain.model.RunQuery;
import io.ecochain.weaver.platform.domain.model.RunSummary;
import io.ecochain.weaver.platform.domain.model.RuntimeResource;
import io.ecochain.weaver.platform.domain.repository.PlatformReadRepository;
import io.ecochain.weaver.platform.domain.repository.PlatformRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@Transactional(readOnly = true)
public class PlatformReadService {
    private final PlatformReadRepository reads;
    private final PlatformRepository platform;
    private final Authorizer authorizer;
    private final ObjectMapper json;
    private final RemoteMcpMountService remoteMcp;

    /**
     * @param remoteMcp mcpServers safe 投影；不可为 null
     */
    public PlatformReadService(PlatformReadRepository reads, PlatformRepository platform,
                               Authorizer authorizer, ObjectMapper json, RemoteMcpMountService remoteMcp) {
        this.reads = reads;
        this.platform = platform;
        this.authorizer = authorizer;
        this.json = json;
        this.remoteMcp = remoteMcp;
    }

    public RunCollection listRuns(Map<String, String> params) {
        authorizer.require("list", "run", "collection");
        RunQuery query = RunQueryParser.parse(params);
        List<RunSummary> rows = reads.listRuns(query);
        boolean more = rows.size() > query.limit();
        List<RunSummary> items = List.copyOf(rows.subList(0, Math.min(rows.size(), query.limit())));
        return new RunCollection(items, more ? RunQueryParser.nextCursor(query, items.getLast()) : null);
    }

    public RunSummary getLineage(UUID id) {
        authorizer.require("read", "run", id.toString());
        return reads.findLineage(id).orElseThrow(() -> new ResourceNotFoundException("run"));
    }

    public AgentDefinition getAgent(UUID id) {
        authorizer.require("read", "agent", id.toString());
        return platform.findAgent(id).orElseThrow(() -> new ResourceNotFoundException("agent"));
    }

    public RuntimeResource getRuntime(UUID id) {
        authorizer.require("read", "runtime", id.toString());
        return platform.findRuntime(id).orElseThrow(() -> new ResourceNotFoundException("runtime"));
    }

    /**
     * Deployment 详情：exact-4 safe configuration + sibling mcpServers 非密投影
     *
     * @param id Deployment ID
     * @return 详情；secrets 永不回显明文
     */
    public DeploymentDetail getDeployment(UUID id) {
        authorizer.require("read", "deployment", id.toString());
        var row = reads.findDeployment(id).orElseThrow(() -> new ResourceNotFoundException("deployment"));
        JsonNode raw;
        try { raw = json.readTree(row.configurationJson()); }
        catch (JsonProcessingException failure) { throw new IllegalStateException("Invalid stored configuration", failure); }
        Map<String, Integer> safe = new LinkedHashMap<>();
        allowInteger(raw, safe, "timeoutMs", 3_600_000);
        allowInteger(raw, safe, "maxOutputTokens", 1_000_000);
        boolean redacted = !raw.isObject() || !raw.equals(json.valueToTree(safe));
        ArrayNode mcpServers = remoteMcp.projectForRevision(row.activeRevisionId());
        return new DeploymentDetail(row.id(),row.name(),row.activeRevisionId(),row.createdAt(),row.agentId(),
                row.agentName(),row.agentVersionId(),row.version(),row.runtimeId(),row.runtimeName(),
                row.revision(),Map.copyOf(safe),redacted,row.admissionSource(),mcpServers);
    }

    private static void allowInteger(JsonNode raw, Map<String, Integer> safe, String key, int maximum) {
        JsonNode value = raw.path(key);
        if (value.isIntegralNumber() && value.canConvertToInt() && value.intValue() > 0 && value.intValue() <= maximum)
            safe.put(key, value.intValue());
    }

    public record RunCollection(List<RunSummary> items,
                                @JsonInclude(JsonInclude.Include.ALWAYS) String nextCursor) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record DeploymentDetail(UUID id, String name, UUID activeRevisionId, Instant createdAt,
                                   UUID agentId, String agentName, UUID agentVersionId, String version,
                                   UUID runtimeId, String runtimeName, int revision,
                                   Map<String, Integer> configuration, boolean configurationRedacted,
                                   String admissionSource, ArrayNode mcpServers) {}
}
