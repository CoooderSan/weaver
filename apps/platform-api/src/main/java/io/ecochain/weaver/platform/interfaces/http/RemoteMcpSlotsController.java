package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.ecochain.weaver.platform.application.RunQueryParser;
import io.ecochain.weaver.platform.application.remotemcp.RemoteMcpMountService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * Extension remoteMcpSlots 读写面：供 Deploy UI/API 读出模板并填写 mcpServers
 * <p>
 * 正在补齐 weaver-000062 能力；非 agent-data digest 的一部分
 */
@RestController
@RequestMapping("/api/v1/agent-versions")
public class RemoteMcpSlotsController {
    private final RemoteMcpMountService remoteMcp;

    /**
     * @param remoteMcp 槽位服务；不可为 null
     */
    public RemoteMcpSlotsController(RemoteMcpMountService remoteMcp) {
        this.remoteMcp = remoteMcp;
    }

    /**
     * @param agentVersionId Agent Version ID
     * @return RemoteMcpSlotsResponse
     */
    @GetMapping("/{agentVersionId}/remote-mcp-slots")
    public ObjectNode getSlots(@PathVariable String agentVersionId) {
        UUID id = RunQueryParser.id(agentVersionId);
        return response(id, remoteMcp.getSlots(id));
    }

    /**
     * @param agentVersionId Agent Version ID
     * @param body ReplaceRemoteMcpSlotsRequest
     * @return RemoteMcpSlotsResponse
     */
    @PutMapping("/{agentVersionId}/remote-mcp-slots")
    public ObjectNode replaceSlots(@PathVariable String agentVersionId, @RequestBody JsonNode body) {
        if (body == null || !body.isObject() || body.size() != 1 || !body.has("remoteMcpSlots")) {
            throw new IllegalArgumentException("ReplaceRemoteMcpSlotsRequest requires remoteMcpSlots only");
        }
        UUID id = RunQueryParser.id(agentVersionId);
        ArrayNode slots = remoteMcp.replaceSlots(id, body.get("remoteMcpSlots"));
        return response(id, slots);
    }

    private static ObjectNode response(UUID agentVersionId, ArrayNode slots) {
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        out.put("agentVersionId", agentVersionId.toString());
        out.set("remoteMcpSlots", slots);
        return out;
    }
}
