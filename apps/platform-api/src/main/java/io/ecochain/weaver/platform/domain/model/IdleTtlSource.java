package io.ecochain.weaver.platform.domain.model;

/**
 * 生效 idle TTL 的来源（Q1：invoke &gt; deployment/workload &gt; 平台缺省）
 */
public enum IdleTtlSource {
    /** 创建会话时显式传入的覆盖值 */
    INVOKE,
    /** runtime_pool_workload.idle_ttl_seconds */
    WORKLOAD,
    /** 平台缺省（无 workload 行或未配置时） */
    PLATFORM
}
