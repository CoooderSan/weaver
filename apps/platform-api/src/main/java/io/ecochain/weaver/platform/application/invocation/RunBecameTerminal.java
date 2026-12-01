package io.ecochain.weaver.platform.application.invocation;

import java.util.UUID;

/**
 * Run 已被持久化为终态，提交后可供同步等待方收口
 *
 * @param runId 已经到达 SUCCEEDED / FAILED / CANCELLED 的 Run
 */
public record RunBecameTerminal(UUID runId) {
}
