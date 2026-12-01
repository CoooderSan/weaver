-- Deployment jobs are not Run outbox events, nor publication commands.
CREATE TABLE deployment_admission_bundle (
    revision_id UUID PRIMARY KEY,
    deployment_id UUID NOT NULL UNIQUE REFERENCES deployment(id),
    agent_version_id UUID NOT NULL REFERENCES agent_publication(agent_version_id),
    runtime_id UUID NOT NULL,
    endpoint TEXT NOT NULL,
    bundle_canonical TEXT NOT NULL CHECK (octet_length(bundle_canonical) BETWEEN 1 AND 4194304),
    request_digest VARCHAR(71) NOT NULL CHECK (request_digest ~ '^sha256:[a-f0-9]{64}$'),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (deployment_id, revision_id) REFERENCES deployment_revision(deployment_id,id),
    FOREIGN KEY (revision_id,agent_version_id,runtime_id) REFERENCES deployment_revision(id,agent_version_id,runtime_id)
);
CREATE TABLE deployment_admission_job (
    revision_id UUID PRIMARY KEY REFERENCES deployment_admission_bundle(revision_id),
    status VARCHAR(8) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','READY','UNKNOWN','REJECTED')),
    attempt_count INTEGER NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    cycle_attempts INTEGER NOT NULL DEFAULT 0 CHECK (cycle_attempts >= 0),
    available_at TIMESTAMPTZ,
    lease_owner UUID,
    fencing_token BIGINT NOT NULL DEFAULT 0 CHECK (fencing_token >= 0),
    lease_expires_at TIMESTAMPTZ,
    reason_code VARCHAR(64),
    receipt_canonical TEXT,
    observed_at TIMESTAMPTZ,
    CHECK ((lease_owner IS NULL) = (lease_expires_at IS NULL)),
    CHECK ((status = 'READY') = (receipt_canonical IS NOT NULL)),
    CHECK (status NOT IN ('READY','REJECTED') OR available_at IS NULL)
);
CREATE INDEX ix_deployment_admission_claim ON deployment_admission_job(available_at,lease_expires_at)
    WHERE available_at IS NOT NULL;
ALTER TABLE deployment_admission_bundle ADD CONSTRAINT fk_admission_bundle_complete_job
    FOREIGN KEY(revision_id) REFERENCES deployment_admission_job(revision_id) DEFERRABLE INITIALLY DEFERRED;
CREATE TABLE deployment_command (
    principal VARCHAR(255) NOT NULL CHECK (length(principal)>0),
    idempotency_key VARCHAR(255) NOT NULL CHECK (length(idempotency_key)>0),
    request_hash VARCHAR(71) NOT NULL CHECK (request_hash ~ '^sha256:[a-f0-9]{64}$'),
    result_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY(principal,idempotency_key),
    FOREIGN KEY(result_id) REFERENCES deployment_admission_bundle(deployment_id) DEFERRABLE INITIALLY DEFERRED
);
CREATE TRIGGER deployment_command_immutable BEFORE UPDATE OR DELETE ON deployment_command
    FOR EACH ROW EXECUTE FUNCTION reject_publication_mutation();
CREATE TRIGGER deployment_admission_bundle_immutable BEFORE UPDATE OR DELETE ON deployment_admission_bundle
    FOR EACH ROW EXECUTE FUNCTION reject_publication_mutation();

-- Prevent dispatch to a different origin after admission. Heartbeat metadata stays mutable.
CREATE FUNCTION protect_managed_runtime_endpoint() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.endpoint IS DISTINCT FROM OLD.endpoint AND EXISTS
        (SELECT 1 FROM deployment_admission_bundle WHERE runtime_id=OLD.id) THEN
        RAISE EXCEPTION 'managed runtime endpoint is immutable';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER managed_runtime_endpoint BEFORE UPDATE ON runtime_registration
    FOR EACH ROW EXECUTE FUNCTION protect_managed_runtime_endpoint();
CREATE FUNCTION protect_managed_revision() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM deployment_admission_bundle WHERE revision_id=OLD.id) THEN
        RAISE EXCEPTION 'managed deployment revision is immutable';
    END IF;
    IF TG_OP = 'DELETE' THEN RETURN OLD; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER managed_revision_immutable BEFORE UPDATE OR DELETE ON deployment_revision
    FOR EACH ROW EXECUTE FUNCTION protect_managed_revision();
