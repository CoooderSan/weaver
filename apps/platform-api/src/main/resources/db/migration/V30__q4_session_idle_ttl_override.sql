-- Q4 TC-01：会话级 idle TTL invoke 覆盖（优先于 workload / 平台缺省）
-- NULL = 未覆盖，回收扫描时回落到 runtime_pool_workload.idle_ttl_seconds。

ALTER TABLE conversation_pool_state
    ADD COLUMN idle_ttl_seconds INT
        CHECK (idle_ttl_seconds IS NULL OR (idle_ttl_seconds BETWEEN 60 AND 604800));
