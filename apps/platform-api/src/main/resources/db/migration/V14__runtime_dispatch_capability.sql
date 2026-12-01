-- Durable provider-neutral fence between Runtime admission and remote dispatch.
CREATE TABLE runtime_dispatch_capability (
    runtime_id UUID NOT NULL REFERENCES runtime_registration(id),
    run_id UUID NOT NULL REFERENCES platform_run(id),
    run_fencing_token BIGINT NOT NULL CHECK (run_fencing_token > 0),
    admission_fencing_token BIGINT NOT NULL CHECK (admission_fencing_token >= 0),
    state VARCHAR(16) NOT NULL CHECK (state IN ('UNKNOWN','RELEASED','SETTLED')),
    acquired_at TIMESTAMPTZ NOT NULL,
    settled_at TIMESTAMPTZ,
    PRIMARY KEY(runtime_id,run_id,run_fencing_token),
    CONSTRAINT ck_runtime_dispatch_capability_settlement CHECK (
        (state = 'UNKNOWN') = (settled_at IS NULL)
    )
);

CREATE INDEX ix_runtime_dispatch_capability_unsettled
    ON runtime_dispatch_capability(runtime_id)
    WHERE state = 'UNKNOWN';

CREATE UNIQUE INDEX ux_runtime_dispatch_capability_one_unknown
    ON runtime_dispatch_capability(runtime_id,run_id)
    WHERE state = 'UNKNOWN';
