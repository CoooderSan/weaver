CREATE TABLE agent_template (
    id UUID PRIMARY KEY,
    name VARCHAR(160) NOT NULL,
    description VARCHAR(4000) NOT NULL,
    draft_revision BIGINT NOT NULL CHECK (draft_revision BETWEEN 1 AND 9007199254740991),
    draft_canonical TEXT NOT NULL CHECK (octet_length(draft_canonical) BETWEEN 1 AND 4194304),
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX agent_template_page ON agent_template(created_at DESC,id DESC);

CREATE TABLE agent_template_version (
    id UUID PRIMARY KEY,
    template_id UUID NOT NULL REFERENCES agent_template(id),
    version VARCHAR(100) NOT NULL,
    response_canonical TEXT NOT NULL CHECK (octet_length(response_canonical) BETWEEN 1 AND 4194304),
    document_canonical TEXT NOT NULL CHECK (octet_length(document_canonical) BETWEEN 1 AND 4194304),
    digest VARCHAR(71) NOT NULL CHECK (digest ~ '^sha256:[a-f0-9]{64}$'),
    runtime_id UUID NOT NULL REFERENCES runtime_registration(id),
    created_at TIMESTAMPTZ NOT NULL,
    UNIQUE(template_id, version),
    UNIQUE(template_id, id)
);
CREATE INDEX agent_template_version_page ON agent_template_version(template_id,created_at DESC,id DESC);

-- Separate immutable response snapshots keep save replay independent of subsequent edits.
CREATE TABLE agent_template_command_result (
    id UUID PRIMARY KEY,
    template_id UUID NOT NULL REFERENCES agent_template(id),
    version_id UUID,
    operation VARCHAR(32) NOT NULL CHECK (operation IN ('template.create','template.save','template.publish')),
    response_canonical TEXT NOT NULL CHECK (octet_length(response_canonical) BETWEEN 1 AND 4194304),
    UNIQUE(id,operation),
    FOREIGN KEY(template_id,version_id) REFERENCES agent_template_version(template_id,id),
    CHECK ((operation = 'template.publish') = (version_id IS NOT NULL))
);
CREATE TABLE agent_template_command (
    principal VARCHAR(255) NOT NULL CHECK (length(principal)>0),
    operation VARCHAR(32) NOT NULL,
    idempotency_key VARCHAR(255) NOT NULL CHECK (length(idempotency_key)>0),
    request_hash VARCHAR(71) NOT NULL CHECK (request_hash ~ '^sha256:[a-f0-9]{64}$'),
    result_id UUID NOT NULL,
    PRIMARY KEY(principal,operation,idempotency_key),
    FOREIGN KEY(result_id,operation) REFERENCES agent_template_command_result(id,operation) DEFERRABLE INITIALLY DEFERRED
);
CREATE FUNCTION guard_agent_template_draft() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' OR NEW.id <> OLD.id OR NEW.created_at <> OLD.created_at
       OR NEW.draft_revision <> OLD.draft_revision + 1 THEN
        RAISE EXCEPTION 'invalid template mutation';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER agent_template_draft_guard BEFORE UPDATE OR DELETE ON agent_template
    FOR EACH ROW EXECUTE FUNCTION guard_agent_template_draft();
CREATE TRIGGER agent_template_version_immutable BEFORE UPDATE OR DELETE ON agent_template_version
    FOR EACH ROW EXECUTE FUNCTION reject_publication_mutation();
CREATE TRIGGER agent_template_result_immutable BEFORE UPDATE OR DELETE ON agent_template_command_result
    FOR EACH ROW EXECUTE FUNCTION reject_publication_mutation();
CREATE TRIGGER agent_template_command_immutable BEFORE UPDATE OR DELETE ON agent_template_command
    FOR EACH ROW EXECUTE FUNCTION reject_publication_mutation();
