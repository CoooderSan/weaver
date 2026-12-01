-- Runtime Agent releases are verified content facts. Paths in these tables are server-only
-- references and must never be projected by the public API.
CREATE TABLE agent_artifact_installation (
    id UUID PRIMARY KEY,
    archive_digest VARCHAR(71) NOT NULL UNIQUE CHECK (archive_digest ~ '^sha256:[a-f0-9]{64}$'),
    runtime_release_digest VARCHAR(71) NOT NULL CHECK (runtime_release_digest ~ '^sha256:[a-f0-9]{64}$'),
    release_manifest_digest VARCHAR(71) NOT NULL CHECK (release_manifest_digest ~ '^sha256:[a-f0-9]{64}$'),
    release_manifest_canonical TEXT NOT NULL CHECK (octet_length(release_manifest_canonical) BETWEEN 1 AND 16777216),
    installed_root_reference TEXT NOT NULL CHECK (length(installed_root_reference) BETWEEN 1 AND 2048),
    created_at TIMESTAMPTZ NOT NULL,
    verified_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE runtime_installed_agent (
    id UUID PRIMARY KEY,
    runtime_id UUID NOT NULL REFERENCES runtime_registration(id),
    artifact_installation_id UUID NOT NULL REFERENCES agent_artifact_installation(id),
    artifact_id VARCHAR(128) NOT NULL CHECK (artifact_id ~ '^[a-zA-Z0-9][a-zA-Z0-9._:@/-]{0,127}$'),
    artifact_digest VARCHAR(71) NOT NULL REFERENCES agent_artifact_document(digest)
        CHECK (artifact_digest ~ '^sha256:[a-f0-9]{64}$'),
    runtime_release_digest VARCHAR(71) NOT NULL CHECK (runtime_release_digest ~ '^sha256:[a-f0-9]{64}$'),
    composition_id VARCHAR(128) NOT NULL CHECK (composition_id ~ '^[a-zA-Z0-9][a-zA-Z0-9._:@/-]{0,127}$'),
    installed_preset VARCHAR(128) NOT NULL CHECK (installed_preset ~ '^[a-zA-Z0-9][a-zA-Z0-9._:@/-]{0,127}$'),
    service_inventory_digest VARCHAR(71) NOT NULL CHECK (service_inventory_digest ~ '^sha256:[a-f0-9]{64}$'),
    trusted_cwd_reference TEXT NOT NULL CHECK (length(trusted_cwd_reference) BETWEEN 1 AND 2048),
    binding_digest VARCHAR(71) NOT NULL CHECK (binding_digest ~ '^sha256:[a-f0-9]{64}$'),
    activation_path VARCHAR(32) NOT NULL CHECK (activation_path IN ('PRESET_FAST_PATH','RESTART_REQUIRED')),
    lifecycle_state VARCHAR(16) NOT NULL CHECK (lifecycle_state IN ('STAGED','ACTIVATING','ACTIVE','RETIRED','FAILED','GCED')),
    state_version BIGINT NOT NULL DEFAULT 0 CHECK (state_version >= 0),
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    retired_at TIMESTAMPTZ,
    gced_at TIMESTAMPTZ,
    CONSTRAINT uq_runtime_installed_agent_content UNIQUE(runtime_id, artifact_installation_id, artifact_id),
    CONSTRAINT uq_runtime_installed_agent_binding UNIQUE(runtime_id, binding_digest),
    CONSTRAINT uq_runtime_installed_agent_identity UNIQUE(id, runtime_id)
);

CREATE INDEX ix_runtime_installed_agent_state ON runtime_installed_agent(runtime_id, lifecycle_state, created_at);
CREATE UNIQUE INDEX uq_runtime_installed_agent_live_preset
    ON runtime_installed_agent(runtime_id, installed_preset)
    WHERE lifecycle_state IN ('STAGED','ACTIVATING','ACTIVE');

CREATE TABLE runtime_catalog_generation (
    id UUID PRIMARY KEY,
    runtime_id UUID NOT NULL REFERENCES runtime_registration(id),
    generation BIGINT NOT NULL CHECK (generation > 0),
    catalog_digest VARCHAR(71) NOT NULL CHECK (catalog_digest ~ '^sha256:[a-f0-9]{64}$'),
    generation_state VARCHAR(16) NOT NULL CHECK (generation_state IN ('PREPARED','ACTIVE','SUPERSEDED','FAILED')),
    previous_generation_id UUID,
    created_at TIMESTAMPTZ NOT NULL,
    activated_at TIMESTAMPTZ,
    CONSTRAINT uq_runtime_catalog_generation UNIQUE(runtime_id, generation),
    CONSTRAINT uq_runtime_catalog_generation_identity UNIQUE(id, runtime_id),
    CONSTRAINT fk_runtime_catalog_previous FOREIGN KEY(previous_generation_id, runtime_id)
        REFERENCES runtime_catalog_generation(id, runtime_id)
);
CREATE INDEX ix_runtime_catalog_digest ON runtime_catalog_generation(runtime_id, catalog_digest);

CREATE TABLE runtime_catalog_generation_member (
    generation_id UUID NOT NULL,
    runtime_id UUID NOT NULL,
    runtime_installed_agent_id UUID NOT NULL,
    binding_digest VARCHAR(71) NOT NULL CHECK (binding_digest ~ '^sha256:[a-f0-9]{64}$'),
    PRIMARY KEY(generation_id, runtime_installed_agent_id),
    CONSTRAINT fk_runtime_catalog_member_generation FOREIGN KEY(generation_id, runtime_id)
        REFERENCES runtime_catalog_generation(id, runtime_id),
    CONSTRAINT fk_runtime_catalog_member_agent FOREIGN KEY(runtime_installed_agent_id, runtime_id)
        REFERENCES runtime_installed_agent(id, runtime_id),
    CONSTRAINT uq_runtime_catalog_generation_preset_binding UNIQUE(generation_id, binding_digest)
);

CREATE TABLE runtime_catalog_head (
    runtime_id UUID PRIMARY KEY REFERENCES runtime_registration(id),
    active_generation_id UUID NOT NULL,
    previous_generation_id UUID,
    head_version BIGINT NOT NULL DEFAULT 0 CHECK (head_version >= 0),
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT fk_runtime_catalog_head_active FOREIGN KEY(active_generation_id, runtime_id)
        REFERENCES runtime_catalog_generation(id, runtime_id),
    CONSTRAINT fk_runtime_catalog_head_previous FOREIGN KEY(previous_generation_id, runtime_id)
        REFERENCES runtime_catalog_generation(id, runtime_id),
    CONSTRAINT ck_runtime_catalog_head_distinct CHECK (previous_generation_id IS NULL OR previous_generation_id <> active_generation_id)
);

CREATE TABLE runtime_installation_job (
    id UUID PRIMARY KEY,
    runtime_id UUID NOT NULL REFERENCES runtime_registration(id),
    runtime_installed_agent_id UUID,
    artifact_installation_id UUID REFERENCES agent_artifact_installation(id),
    operation VARCHAR(16) NOT NULL CHECK (operation IN ('INSTALL','RETIRE','GC')),
    job_state VARCHAR(32) NOT NULL CHECK (job_state IN ('PENDING','RUNNING','WAITING_FOR_RESTART','SUCCEEDED','FAILED')),
    activation_path VARCHAR(32) CHECK (activation_path IN ('PRESET_FAST_PATH','RESTART_REQUIRED')),
    expected_generation BIGINT CHECK (expected_generation >= 0),
    observed_generation BIGINT CHECK (observed_generation >= 0),
    error_code VARCHAR(100) CHECK (error_code ~ '^[a-z][a-z0-9-]{0,99}$'),
    manual_action_required BOOLEAN NOT NULL DEFAULT FALSE,
    checkpoint JSONB NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(checkpoint) = 'object'),
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    completed_at TIMESTAMPTZ,
    CONSTRAINT uq_runtime_installation_job_identity UNIQUE(id, runtime_id),
    CONSTRAINT fk_runtime_installation_job_agent FOREIGN KEY(runtime_installed_agent_id, runtime_id)
        REFERENCES runtime_installed_agent(id, runtime_id)
);

CREATE TABLE runtime_installation_job_member (
    job_id UUID NOT NULL,
    runtime_installed_agent_id UUID NOT NULL,
    runtime_id UUID NOT NULL,
    PRIMARY KEY(job_id, runtime_installed_agent_id),
    CONSTRAINT fk_runtime_installation_job_member_job
        FOREIGN KEY(job_id, runtime_id)
        REFERENCES runtime_installation_job(id, runtime_id),
    CONSTRAINT fk_runtime_installation_job_member_agent
        FOREIGN KEY(runtime_installed_agent_id, runtime_id)
        REFERENCES runtime_installed_agent(id, runtime_id)
);

CREATE INDEX ix_runtime_installation_job_recovery
    ON runtime_installation_job(job_state, updated_at)
    WHERE job_state IN ('PENDING','RUNNING','WAITING_FOR_RESTART');

CREATE TABLE runtime_installation_command (
    principal VARCHAR(255) NOT NULL CHECK (length(principal) > 0),
    operation VARCHAR(16) NOT NULL CHECK (operation IN ('INSTALL','RETIRE','GC')),
    idempotency_key VARCHAR(255) NOT NULL CHECK (length(idempotency_key) > 0),
    request_hash VARCHAR(71) NOT NULL CHECK (request_hash ~ '^sha256:[a-f0-9]{64}$'),
    job_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY(principal, operation, idempotency_key),
    CONSTRAINT fk_runtime_installation_command_job FOREIGN KEY(job_id)
        REFERENCES runtime_installation_job(id) DEFERRABLE INITIALLY DEFERRED
);

ALTER TABLE agent_publication ADD COLUMN runtime_installed_agent_id UUID;
ALTER TABLE agent_publication ADD CONSTRAINT fk_agent_publication_installation
    FOREIGN KEY(runtime_installed_agent_id, runtime_id)
    REFERENCES runtime_installed_agent(id, runtime_id);
ALTER TABLE agent_publication ADD CONSTRAINT uq_agent_publication_installation_lineage
    UNIQUE(agent_version_id, runtime_installed_agent_id);

CREATE FUNCTION protect_agent_installation_content() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'agent artifact installations are immutable';
END;
$$;

CREATE TRIGGER agent_artifact_installation_immutable
BEFORE UPDATE OR DELETE ON agent_artifact_installation
FOR EACH ROW EXECUTE FUNCTION protect_agent_installation_content();

CREATE FUNCTION protect_runtime_installed_agent_identity() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN RAISE EXCEPTION 'runtime installed Agent identity is immutable'; END IF;
    IF NEW.runtime_id IS DISTINCT FROM OLD.runtime_id
       OR NEW.artifact_installation_id IS DISTINCT FROM OLD.artifact_installation_id
       OR NEW.artifact_id IS DISTINCT FROM OLD.artifact_id
       OR NEW.artifact_digest IS DISTINCT FROM OLD.artifact_digest
       OR NEW.runtime_release_digest IS DISTINCT FROM OLD.runtime_release_digest
       OR NEW.composition_id IS DISTINCT FROM OLD.composition_id
       OR NEW.installed_preset IS DISTINCT FROM OLD.installed_preset
       OR NEW.service_inventory_digest IS DISTINCT FROM OLD.service_inventory_digest
       OR NEW.trusted_cwd_reference IS DISTINCT FROM OLD.trusted_cwd_reference
       OR NEW.binding_digest IS DISTINCT FROM OLD.binding_digest
       OR NEW.activation_path IS DISTINCT FROM OLD.activation_path
       OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
        RAISE EXCEPTION 'runtime installed Agent identity is immutable';
    END IF;
    IF NEW.state_version <> OLD.state_version + 1 THEN
        RAISE EXCEPTION 'runtime installed Agent state version must advance once';
    END IF;
    IF NOT ((OLD.lifecycle_state = 'STAGED' AND NEW.lifecycle_state IN ('ACTIVATING','FAILED'))
         OR (OLD.lifecycle_state = 'ACTIVATING' AND NEW.lifecycle_state IN ('ACTIVE','FAILED'))
         OR (OLD.lifecycle_state = 'ACTIVE' AND NEW.lifecycle_state = 'RETIRED')
         OR (OLD.lifecycle_state = 'RETIRED' AND NEW.lifecycle_state = 'GCED')) THEN
        RAISE EXCEPTION 'invalid runtime installed Agent state transition';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER runtime_installed_agent_identity_immutable
BEFORE UPDATE OR DELETE ON runtime_installed_agent
FOR EACH ROW EXECUTE FUNCTION protect_runtime_installed_agent_identity();

CREATE FUNCTION reject_runtime_lifecycle_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'runtime lifecycle record is immutable';
END;
$$;

CREATE TRIGGER runtime_catalog_generation_member_immutable
BEFORE UPDATE OR DELETE ON runtime_catalog_generation_member
FOR EACH ROW EXECUTE FUNCTION reject_runtime_lifecycle_mutation();
CREATE TRIGGER runtime_installation_command_immutable
BEFORE UPDATE OR DELETE ON runtime_installation_command
FOR EACH ROW EXECUTE FUNCTION reject_runtime_lifecycle_mutation();
CREATE TRIGGER runtime_installation_job_member_immutable
BEFORE UPDATE OR DELETE ON runtime_installation_job_member
FOR EACH ROW EXECUTE FUNCTION reject_runtime_lifecycle_mutation();

CREATE FUNCTION protect_runtime_catalog_generation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN RAISE EXCEPTION 'runtime catalog generation is immutable'; END IF;
    IF NEW.id IS DISTINCT FROM OLD.id OR NEW.runtime_id IS DISTINCT FROM OLD.runtime_id
       OR NEW.generation IS DISTINCT FROM OLD.generation OR NEW.catalog_digest IS DISTINCT FROM OLD.catalog_digest
       OR NEW.previous_generation_id IS DISTINCT FROM OLD.previous_generation_id
       OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
        RAISE EXCEPTION 'runtime catalog generation identity is immutable';
    END IF;
    IF NOT (OLD.generation_state = 'PREPARED' AND NEW.generation_state IN ('ACTIVE','FAILED')
         OR OLD.generation_state = 'ACTIVE' AND NEW.generation_state = 'SUPERSEDED') THEN
        RAISE EXCEPTION 'invalid runtime catalog generation transition';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER runtime_catalog_generation_identity_immutable
BEFORE UPDATE OR DELETE ON runtime_catalog_generation
FOR EACH ROW EXECUTE FUNCTION protect_runtime_catalog_generation();
