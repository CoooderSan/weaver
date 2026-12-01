package io.ecochain.weaver.platform.domain.repository;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * remote MCP 挂载配套持久化：Deployment Revision 终值与 Agent Version 槽位模板
 */
public interface RemoteMcpMountRepository {
    /**
     * 写入 Revision 的 mcpServers 终值（write-once）
     *
     * @param revisionId Revision ID
     * @param mcpServersJson 规范化 JSON 数组文本
     * @param now 创建时间
     */
    void insertRevisionMcpServers(UUID revisionId, String mcpServersJson, Instant now);

    /**
     * @param revisionId Revision ID
     * @return 持久化 JSON 数组文本；缺省 empty
     */
    Optional<String> findRevisionMcpServers(UUID revisionId);

    /**
     * 读取 Agent Version 槽位模板
     *
     * @param agentVersionId Agent Version ID
     * @return JSON 数组文本；缺省 empty
     */
    Optional<String> findSlots(UUID agentVersionId);

    /**
     * 替换 Agent Version 槽位模板
     *
     * @param agentVersionId Agent Version ID
     * @param slotsJson 规范化 JSON 数组文本
     * @param now 时间戳
     */
    void replaceSlots(UUID agentVersionId, String slotsJson, Instant now);
}
