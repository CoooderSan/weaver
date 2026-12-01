-- Provider-neutral durable recovery identity and observation.
-- Execution identities are opaque provider values; no legacy session/preset/gateway
-- or provider JSONL fields belong in this projection.
CREATE TABLE runtime_execution_recovery (
    run_id UUID PRIMARY KEY REFERENCES platform_run(id),
    runtime_id UUID NOT NULL REFERENCES runtime_registration(id),
    execution_id VARCHAR(255) NOT NULL CHECK (execution_id <> '' AND execution_id !~ '[[:cntrl:]]'),
    execution_accepted BOOLEAN NOT NULL,
    terminal_signal VARCHAR(16) NOT NULL CHECK (terminal_signal IN ('NONE','COMPLETED','ABORTED','FAILED','AMBIGUOUS')),
    observed_at TIMESTAMPTZ NOT NULL,
    completed_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_runtime_execution_recovery_identity UNIQUE (runtime_id, execution_id),
    CONSTRAINT ck_runtime_execution_recovery_terminal CHECK (
        (execution_accepted OR terminal_signal = 'NONE')
        AND ((terminal_signal IN ('COMPLETED','ABORTED','FAILED')) = (completed_at IS NOT NULL))
    )
);

CREATE INDEX ix_runtime_execution_recovery_pending
    ON runtime_execution_recovery(runtime_id, updated_at)
    WHERE terminal_signal IN ('NONE','AMBIGUOUS');
