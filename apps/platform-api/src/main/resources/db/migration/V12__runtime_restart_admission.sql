-- Runtime process identity and restart admission are durable control-plane facts.
-- A logical Runtime keeps its id across Gateway process incarnations.
CREATE TABLE runtime_execution_admission (
    runtime_id UUID PRIMARY KEY REFERENCES runtime_registration(id),
    admission_state VARCHAR(16) NOT NULL CHECK (admission_state IN ('OPEN','DRAINING','BLOCKED')),
    active_runtime_instance_id VARCHAR(160),
    active_incarnation_id UUID,
    active_config_digest VARCHAR(71) CHECK (active_config_digest IS NULL OR active_config_digest ~ '^sha256:[a-f0-9]{64}$'),
    previous_incarnation_id UUID,
    previous_config_digest VARCHAR(71) CHECK (previous_config_digest IS NULL OR previous_config_digest ~ '^sha256:[a-f0-9]{64}$'),
    expected_config_digest VARCHAR(71) CHECK (expected_config_digest IS NULL OR expected_config_digest ~ '^sha256:[a-f0-9]{64}$'),
    active_restart_job_id UUID UNIQUE,
    restart_deadline_at TIMESTAMPTZ,
    fencing_token BIGINT NOT NULL DEFAULT 0 CHECK (fencing_token >= 0),
    observed_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT fk_runtime_restart_job FOREIGN KEY(active_restart_job_id, runtime_id)
        REFERENCES runtime_installation_job(id, runtime_id),
    CONSTRAINT ck_runtime_admission_identity_pair CHECK (
        (active_incarnation_id IS NULL) = (active_config_digest IS NULL)
    ),
    CONSTRAINT ck_runtime_admission_restart CHECK (
        (admission_state = 'OPEN' AND active_restart_job_id IS NULL AND restart_deadline_at IS NULL)
        OR (admission_state IN ('DRAINING','BLOCKED') AND active_restart_job_id IS NOT NULL AND restart_deadline_at IS NOT NULL)
    )
);

CREATE INDEX ix_runtime_execution_admission_restart
    ON runtime_execution_admission(admission_state, restart_deadline_at)
    WHERE admission_state <> 'OPEN';
