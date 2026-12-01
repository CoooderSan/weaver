package io.ecochain.weaver.platform.application.remotemcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.ecochain.weaver.platform.application.ResourceNotFoundException;
import io.ecochain.weaver.platform.application.security.Authorizer;
import io.ecochain.weaver.platform.domain.repository.AgentVersionRepository;
import io.ecochain.weaver.platform.domain.repository.RemoteMcpMountRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Extension remoteMcpSlots 与 Deployment mcpServers 配套读写服务
 */
@Service
public class RemoteMcpMountService {
    private final RemoteMcpMountRepository mounts;
    private final AgentVersionRepository versions;
    private final RemoteMcpServersValidator validator;
    private final Authorizer authorizer;
    private final ObjectMapper json;
    private final Clock clock;

    /**
     * @param mounts 持久化；不可为 null
     * @param versions Agent Version 仓库；不可为 null
     * @param validator 校验器；不可为 null
     * @param authorizer 鉴权；不可为 null
     * @param json Jackson；不可为 null
     * @param clock 时钟；不可为 null
     */
    public RemoteMcpMountService(RemoteMcpMountRepository mounts, AgentVersionRepository versions,
                                 RemoteMcpServersValidator validator, Authorizer authorizer,
                                 ObjectMapper json, Clock clock) {
        this.mounts = Objects.requireNonNull(mounts);
        this.versions = Objects.requireNonNull(versions);
        this.validator = Objects.requireNonNull(validator);
        this.authorizer = Objects.requireNonNull(authorizer);
        this.json = Objects.requireNonNull(json);
        this.clock = Objects.requireNonNull(clock);
    }

    /**
     * 读取 Agent Version 槽位模板
     *
     * @param agentVersionId Agent Version ID
     * @return 槽位数组（可能为空）
     */
    @Transactional(readOnly = true)
    public ArrayNode getSlots(UUID agentVersionId) {
        authorizer.require("read", "agent", agentVersionId.toString());
        ensureVersion(agentVersionId);
        return readSlots(agentVersionId);
    }

    /**
     * 替换 Agent Version 槽位模板
     *
     * @param agentVersionId Agent Version ID
     * @param slots 请求体中的 remoteMcpSlots
     * @return 规范化后的槽位数组
     */
    @Transactional
    public ArrayNode replaceSlots(UUID agentVersionId, JsonNode slots) {
        authorizer.require("update", "agent", agentVersionId.toString());
        ensureVersion(agentVersionId);
        ArrayNode normalized = validator.validateSlots(slots);
        mounts.replaceSlots(agentVersionId, normalized.toString(), Instant.now(clock));
        return normalized;
    }

    /**
     * 供 Deployment 创建路径读取槽位（调用方已做 create 鉴权）
     *
     * @param agentVersionId Agent Version ID
     * @return 槽位数组
     */
    @Transactional(readOnly = true)
    public ArrayNode slotsForAdmission(UUID agentVersionId) {
        return readSlots(agentVersionId);
    }

    /**
     * 校验 mcpServers 并写入 Revision companion 表；空数组不落库
     *
     * @param revisionId Revision ID
     * @param agentVersionId 用于槽位匹配
     * @param mcpServers 请求 sibling；可空
     */
    @Transactional
    public void persistForRevision(UUID revisionId, UUID agentVersionId, JsonNode mcpServers) {
        ArrayNode normalized = validator.validateAndNormalize(mcpServers, readSlots(agentVersionId));
        if (normalized.isEmpty()) {
            return;
        }
        mounts.insertRevisionMcpServers(revisionId, normalized.toString(), Instant.now(clock));
    }

    /**
     * Safe 投影 Revision mcpServers
     *
     * @param revisionId Revision ID
     * @return 投影数组
     */
    @Transactional(readOnly = true)
    public ArrayNode projectForRevision(UUID revisionId) {
        return mounts.findRevisionMcpServers(revisionId)
                .map(raw -> {
                    try {
                        return validator.projectSafe(json.readTree(raw));
                    } catch (Exception failure) {
                        throw new IllegalStateException("Invalid stored mcpServers", failure);
                    }
                })
                .orElseGet(JsonNodeFactory.instance::arrayNode);
    }

    private ArrayNode readSlots(UUID agentVersionId) {
        return mounts.findSlots(agentVersionId)
                .map(raw -> {
                    try {
                        JsonNode node = json.readTree(raw);
                        return node.isArray() ? (ArrayNode) node : JsonNodeFactory.instance.arrayNode();
                    } catch (Exception failure) {
                        throw new IllegalStateException("Invalid stored remoteMcpSlots", failure);
                    }
                })
                .orElseGet(JsonNodeFactory.instance::arrayNode);
    }

    private void ensureVersion(UUID agentVersionId) {
        versions.findById(agentVersionId).orElseThrow(() -> new ResourceNotFoundException("agent version"));
    }
}
