-- Intent 0jBRf88DbD：
-- R1 准入回执平台投影（权威 + 平台可读）；host emptyDir 仅本地缓存
-- R2/S3 lineage 全局唯一：host_state_lineage_id 不可被两个 runtime 复用

CREATE TABLE runtime_host_admission_receipt (
    runtime_id UUID NOT NULL REFERENCES runtime_registration(id),
    deployment_revision_id UUID NOT NULL,
    receipt_canonical TEXT NOT NULL CHECK (octet_length(receipt_canonical) BETWEEN 1 AND 4194304),
    admitted_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (runtime_id, deployment_revision_id)
);

CREATE INDEX ix_runtime_host_admission_receipt_updated
    ON runtime_host_admission_receipt(updated_at);

-- 单行全局唯一键：同一 lineage 只能钉在一个 runtime 上
CREATE UNIQUE INDEX uq_runtime_host_lineage_id
    ON runtime_host_lineage(host_state_lineage_id);
