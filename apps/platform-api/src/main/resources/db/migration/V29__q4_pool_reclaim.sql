-- Q4：池级 idle TTL 回收 + sticky + host lineage 平台投影（出 emptyDir）。
-- reclaimState 落旁表，避免改写 conversation 聚合根对外投影合同。

CREATE TABLE control_plane_lease (
    lease_key TEXT PRIMARY KEY,
    owner TEXT NOT NULL CHECK (length(owner) > 0 AND length(owner) <= 255),
    expires_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE conversation_pool_state (
    conversation_id UUID PRIMARY KEY REFERENCES conversation(id),
    reclaim_state VARCHAR(16) NOT NULL DEFAULT 'hot'
        CHECK (reclaim_state IN ('hot', 'reclaiming', 'cold')),
    sticky_replica_id VARCHAR(255),
    sticky_endpoint VARCHAR(512),
    sticky_updated_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX ix_conversation_pool_state_reclaim
    ON conversation_pool_state(reclaim_state, updated_at);

-- 池级工作负载绑定：一个 runtime 对应一个 Deployment/HPA 族。
CREATE TABLE runtime_pool_workload (
    runtime_id UUID PRIMARY KEY REFERENCES runtime_registration(id),
    namespace TEXT NOT NULL CHECK (length(namespace) > 0 AND length(namespace) <= 253),
    deployment_name TEXT NOT NULL CHECK (length(deployment_name) > 0 AND length(deployment_name) <= 253),
    hpa_name TEXT CHECK (hpa_name IS NULL OR (length(hpa_name) > 0 AND length(hpa_name) <= 253)),
    warm_replicas INT NOT NULL DEFAULT 2 CHECK (warm_replicas BETWEEN 1 AND 64),
    pool_state VARCHAR(16) NOT NULL DEFAULT 'warm'
        CHECK (pool_state IN ('warm', 'drain', 'cold')),
    idle_ttl_seconds INT NOT NULL DEFAULT 1800 CHECK (idle_ttl_seconds BETWEEN 60 AND 604800),
    updated_at TIMESTAMPTZ NOT NULL
);

-- 权威 host lineage 投影：scale→0 清 emptyDir 后由 host hydrate，admission 仍以平台钉死的 lineage 为准。
CREATE TABLE runtime_host_lineage (
    runtime_id UUID PRIMARY KEY REFERENCES runtime_registration(id),
    host_state_lineage_id UUID NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);
