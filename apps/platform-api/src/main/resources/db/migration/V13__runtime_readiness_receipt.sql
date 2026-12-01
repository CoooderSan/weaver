-- Provider-neutral readiness evidence. UNKNOWN is durable before any external verification.
CREATE INDEX ix_runtime_installation_job_runtime ON runtime_installation_job(runtime_id);

CREATE TABLE runtime_readiness_receipt (
    challenge_id UUID PRIMARY KEY,
    runtime_id UUID NOT NULL REFERENCES runtime_registration(id),
    job_id UUID NOT NULL,
    phase VARCHAR(32) NOT NULL CHECK (phase IN ('LIVE_ACTIVATION','RESTART')),
    runtime_instance_id VARCHAR(160) NOT NULL CHECK (runtime_instance_id ~ '^[a-zA-Z0-9][a-zA-Z0-9._:@/-]{0,127}$'),
    runtime_release_digest VARCHAR(71) NOT NULL CHECK (runtime_release_digest ~ '^sha256:[a-f0-9]{64}$'),
    composition_set_digest VARCHAR(71) NOT NULL CHECK (composition_set_digest ~ '^sha256:[a-f0-9]{64}$'),
    binding_set_digest VARCHAR(71) NOT NULL CHECK (binding_set_digest ~ '^sha256:[a-f0-9]{64}$'),
    incarnation_id UUID NOT NULL,
    config_digest VARCHAR(71) NOT NULL CHECK (config_digest ~ '^sha256:[a-f0-9]{64}$'),
    fencing_token BIGINT NOT NULL CHECK (fencing_token >= 0),
    challenge_digest VARCHAR(71) NOT NULL UNIQUE CHECK (challenge_digest ~ '^sha256:[a-f0-9]{64}$'),
    receipt_schema_version VARCHAR(64) NOT NULL CHECK (receipt_schema_version = 'weaver.runtime-readiness-receipt.v1'),
    outcome VARCHAR(16) NOT NULL CHECK (outcome IN ('READY','REJECTED','UNKNOWN')),
    reason_code VARCHAR(64) NOT NULL CHECK (reason_code ~ '^[a-z][a-z0-9-]{0,63}$'),
    evidence_digest VARCHAR(71) NOT NULL CHECK (evidence_digest ~ '^sha256:[a-f0-9]{64}$'),
    receipt_digest VARCHAR(71) NOT NULL CHECK (receipt_digest ~ '^sha256:[a-f0-9]{64}$'),
    challenged_at TIMESTAMPTZ NOT NULL,
    decided_at TIMESTAMPTZ,
    CONSTRAINT fk_runtime_readiness_job FOREIGN KEY(job_id,runtime_id)
        REFERENCES runtime_installation_job(id,runtime_id),
    CONSTRAINT uq_runtime_readiness_identity UNIQUE(runtime_id,job_id,phase,runtime_release_digest,
        composition_set_digest,binding_set_digest,runtime_instance_id,incarnation_id,config_digest,fencing_token),
    CONSTRAINT ck_runtime_readiness_restart_fence CHECK (phase <> 'RESTART' OR fencing_token > 0),
    CONSTRAINT ck_runtime_readiness_decision CHECK ((outcome = 'UNKNOWN') = (decided_at IS NULL))
);

CREATE INDEX ix_runtime_readiness_job ON runtime_readiness_receipt(runtime_id,job_id,phase);
