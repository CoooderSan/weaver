CREATE TABLE agent_definition (
    id UUID PRIMARY KEY,
    name VARCHAR(160) NOT NULL,
    description TEXT NOT NULL DEFAULT '',
    owner_id VARCHAR(255) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_agent_definition_owner_name UNIQUE (owner_id, name)
);

CREATE TABLE agent_version (
    id UUID PRIMARY KEY,
    agent_id UUID NOT NULL REFERENCES agent_definition(id),
    version VARCHAR(100) NOT NULL,
    artifact_uri TEXT NOT NULL,
    digest VARCHAR(71) NOT NULL CHECK (digest ~ '^sha256:[a-f0-9]{64}$'),
    manifest JSONB NOT NULL CHECK (jsonb_typeof(manifest) = 'object'),
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_agent_version_label UNIQUE (agent_id, version),
    CONSTRAINT uq_agent_version_digest UNIQUE (agent_id, digest)
);

CREATE OR REPLACE FUNCTION reject_agent_version_mutation()
RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'agent versions are immutable';
END;
$$;

CREATE TRIGGER agent_version_immutable
BEFORE UPDATE OR DELETE ON agent_version
FOR EACH ROW EXECUTE FUNCTION reject_agent_version_mutation();

CREATE TABLE runtime_registration (
    id UUID PRIMARY KEY,
    name VARCHAR(160) NOT NULL UNIQUE,
    adapter_version VARCHAR(100) NOT NULL,
    endpoint TEXT NOT NULL,
    capabilities JSONB NOT NULL,
    studio_metadata JSONB NOT NULL,
    health VARCHAR(32) NOT NULL CHECK (health IN ('unknown', 'healthy', 'degraded', 'offline')),
    last_heartbeat_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE deployment (
    id UUID PRIMARY KEY,
    name VARCHAR(160) NOT NULL UNIQUE,
    active_revision_id UUID,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE deployment_revision (
    id UUID PRIMARY KEY,
    deployment_id UUID NOT NULL REFERENCES deployment(id),
    revision INTEGER NOT NULL CHECK (revision > 0),
    agent_version_id UUID NOT NULL REFERENCES agent_version(id),
    runtime_id UUID NOT NULL REFERENCES runtime_registration(id),
    configuration JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_deployment_revision UNIQUE (deployment_id, revision),
    CONSTRAINT uq_deployment_revision_identity UNIQUE (deployment_id, id),
    CONSTRAINT uq_deployment_revision_run_binding UNIQUE (id, agent_version_id, runtime_id)
);

ALTER TABLE deployment
    ADD CONSTRAINT fk_deployment_active_revision
    FOREIGN KEY (id, active_revision_id) REFERENCES deployment_revision(deployment_id, id);

CREATE TABLE platform_run (
    id UUID PRIMARY KEY,
    deployment_revision_id UUID NOT NULL REFERENCES deployment_revision(id),
    agent_version_id UUID NOT NULL REFERENCES agent_version(id),
    runtime_id UUID NOT NULL REFERENCES runtime_registration(id),
    session_id VARCHAR(255),
    status VARCHAR(32) NOT NULL CHECK (status IN ('QUEUED', 'DISPATCHING', 'RUNNING', 'SUCCEEDED', 'FAILED', 'CANCELLED')),
    input JSONB NOT NULL,
    result JSONB,
    idempotency_scope VARCHAR(255) NOT NULL,
    idempotency_key VARCHAR(255) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    state_version BIGINT NOT NULL DEFAULT 0 CHECK (state_version >= 0),
    lease_owner VARCHAR(255),
    fencing_token BIGINT NOT NULL DEFAULT 0 CHECK (fencing_token >= 0),
    lease_expires_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_run_idempotency UNIQUE (idempotency_scope, idempotency_key),
    CONSTRAINT fk_run_revision_binding
        FOREIGN KEY (deployment_revision_id, agent_version_id, runtime_id)
        REFERENCES deployment_revision(id, agent_version_id, runtime_id)
);

CREATE INDEX ix_platform_run_dispatch
    ON platform_run(status, lease_expires_at, created_at);

CREATE TABLE run_event (
    id BIGSERIAL PRIMARY KEY,
    run_id UUID NOT NULL REFERENCES platform_run(id),
    session_id VARCHAR(255) NOT NULL,
    cursor BIGINT NOT NULL CHECK (cursor >= 0),
    event_type VARCHAR(160) NOT NULL,
    payload JSONB NOT NULL CHECK (jsonb_typeof(payload) = 'object'),
    occurred_at TIMESTAMPTZ NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_run_event_cursor UNIQUE (run_id, cursor)
);

CREATE TABLE run_result (
    run_id UUID PRIMARY KEY REFERENCES platform_run(id),
    outcome VARCHAR(32) NOT NULL CHECK (outcome IN ('succeeded', 'failed', 'cancelled')),
    summary TEXT,
    output JSONB,
    artifacts JSONB NOT NULL DEFAULT '[]'::jsonb,
    completed_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE audit_record (
    id UUID PRIMARY KEY,
    actor VARCHAR(255) NOT NULL,
    action VARCHAR(160) NOT NULL,
    resource_type VARCHAR(100) NOT NULL,
    resource_id VARCHAR(255) NOT NULL,
    details JSONB NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX ix_audit_record_resource
    ON audit_record(resource_type, resource_id, occurred_at);

CREATE TABLE outbox_event (
    id UUID PRIMARY KEY,
    aggregate_type VARCHAR(100) NOT NULL,
    aggregate_id UUID NOT NULL,
    event_type VARCHAR(160) NOT NULL,
    payload JSONB NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'CLAIMED', 'PUBLISHED')),
    attempt_count INTEGER NOT NULL DEFAULT 0,
    available_at TIMESTAMPTZ NOT NULL,
    lease_owner VARCHAR(255),
    fencing_token BIGINT NOT NULL DEFAULT 0,
    lease_expires_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    published_at TIMESTAMPTZ
);

CREATE INDEX ix_outbox_event_claim
    ON outbox_event(status, available_at, lease_expires_at, created_at);

CREATE UNIQUE INDEX uq_outbox_run_dispatch
    ON outbox_event(aggregate_id, event_type)
    WHERE event_type = 'run.dispatch';
