-- Durable operator decision for an uncertain runtime dispatch/recovery.
-- This receipt is provider-neutral and never stores provider journal payloads.
CREATE TABLE runtime_operator_settlement (
    idempotency_key VARCHAR(255) PRIMARY KEY,
    run_id UUID NOT NULL REFERENCES platform_run(id),
    runtime_id UUID NOT NULL REFERENCES runtime_registration(id),
    fencing_token BIGINT NOT NULL CHECK (fencing_token > 0),
    actor VARCHAR(255) NOT NULL CHECK (actor <> '' AND actor !~ '[[:cntrl:]]'),
    reason VARCHAR(512) NOT NULL CHECK (reason <> '' AND reason !~ '[[:cntrl:]]'),
    evidence_digest VARCHAR(71) NOT NULL CHECK (evidence_digest ~ '^sha256:[a-f0-9]{64}$'),
    decision VARCHAR(16) NOT NULL CHECK (decision IN ('SETTLED','RELEASED')),
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_runtime_operator_settlement_fence UNIQUE (run_id, runtime_id, fencing_token)
);
