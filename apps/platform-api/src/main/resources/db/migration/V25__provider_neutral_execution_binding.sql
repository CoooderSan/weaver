-- Canonical provider-neutral execution authority for immutable deployment revisions.
-- Older compatibility paths keep their binding journal; Pi and future providers use this
-- platform-owned projection instead of a mutable capability declaration.
CREATE TABLE runtime_execution_binding (
    deployment_revision_id UUID PRIMARY KEY REFERENCES deployment_revision(id),
    deployment_id UUID NOT NULL REFERENCES deployment(id),
    agent_version_id UUID NOT NULL REFERENCES agent_version(id),
    runtime_id UUID NOT NULL REFERENCES runtime_registration(id),
    provider VARCHAR(64) NOT NULL CHECK (provider ~ '^[A-Za-z0-9][A-Za-z0-9_.-]*$'),
    binding_digest VARCHAR(71) NOT NULL CHECK (binding_digest ~ '^sha256:[a-f0-9]{64}$'),
    created_at TIMESTAMPTZ NOT NULL DEFAULT date_trunc('milliseconds', clock_timestamp()),
    CONSTRAINT fk_runtime_execution_binding_revision
        FOREIGN KEY (deployment_id, deployment_revision_id)
        REFERENCES deployment_revision(deployment_id, id),
    CONSTRAINT fk_runtime_execution_binding_revision_execution
        FOREIGN KEY (deployment_revision_id, agent_version_id, runtime_id)
        REFERENCES deployment_revision(id, agent_version_id, runtime_id),
    CONSTRAINT uq_runtime_execution_binding_identity
        UNIQUE (deployment_revision_id, deployment_id, agent_version_id, runtime_id)
);

CREATE INDEX ix_runtime_execution_binding_runtime
    ON runtime_execution_binding(runtime_id);

CREATE FUNCTION reject_runtime_execution_binding_mutation()
RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'runtime execution bindings are immutable';
    END IF;
    IF NEW.binding_digest <> 'sha256:' || encode(sha256(convert_to(
        '{"agentVersionId":' || to_json(NEW.agent_version_id::text)::text
        || ',"deploymentId":' || to_json(NEW.deployment_id::text)::text
        || ',"deploymentRevisionId":' || to_json(NEW.deployment_revision_id::text)::text
        || ',"provider":' || to_json(NEW.provider)::text
        || ',"runtimeId":' || to_json(NEW.runtime_id::text)::text || '}', 'UTF8')), 'hex') THEN
        RAISE EXCEPTION 'runtime execution binding digest mismatch' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER runtime_execution_binding_immutable
BEFORE INSERT OR UPDATE OR DELETE ON runtime_execution_binding
FOR EACH ROW EXECUTE FUNCTION reject_runtime_execution_binding_mutation();
