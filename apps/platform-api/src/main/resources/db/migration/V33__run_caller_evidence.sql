-- Write-once caller evidence for a Run's call chain (deployment / invocation-key identity).
-- Never stores credentials; only deployment binding and the authenticated actor subject.
-- Issue #22 第一刀：独立恢复 PR 另占用 V33__operator_unrecoverable_decision。
-- 恢复合入后本文件必须改号 rebase，不得把恢复半成品绑回本分支。
CREATE TABLE run_caller_evidence (
    run_id UUID PRIMARY KEY REFERENCES platform_run(id),
    evidence JSONB NOT NULL CHECK (jsonb_typeof(evidence) = 'object'),
    created_at TIMESTAMPTZ NOT NULL
);
