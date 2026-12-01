package io.ecochain.weaver.platform.application.invocation;

import java.util.UUID;

/**
 * 至少一条 RunEvent 已插入，提交后可供 SSE 订阅方按游标补拉
 *
 * @param runId 刚刚写入事件的 Run
 */
public record RunEventsCommitted(UUID runId) {
}
