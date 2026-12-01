-- Agent data bytes are TEXT, never JSONB reserialized for identity.
CREATE TABLE agent_artifact_document (
    digest VARCHAR(71) PRIMARY KEY CHECK (digest ~ '^sha256:[a-f0-9]{64}$'),
    document_canonical TEXT NOT NULL CHECK (octet_length(document_canonical) BETWEEN 1 AND 4194304),
    created_at TIMESTAMPTZ NOT NULL
);

ALTER TABLE agent_version ADD CONSTRAINT uq_agent_version_content UNIQUE (id, digest);

CREATE TABLE agent_publication (
    agent_version_id UUID PRIMARY KEY,
    artifact_digest VARCHAR(71) NOT NULL REFERENCES agent_artifact_document(digest),
    runtime_id UUID NOT NULL REFERENCES runtime_registration(id),
    catalog_digest VARCHAR(71) NOT NULL CHECK (catalog_digest ~ '^sha256:[a-f0-9]{64}$'),
    host_state_lineage_id UUID NOT NULL,
    source_kind VARCHAR(11) NOT NULL CHECK (source_kind IN ('prebuilt', 'declarative')),
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT fk_publication_version_content FOREIGN KEY (agent_version_id, artifact_digest)
        REFERENCES agent_version(id, digest)
);

CREATE TABLE resource_command (
    principal VARCHAR(255) NOT NULL CHECK (length(principal) > 0),
    operation VARCHAR(100) NOT NULL CHECK (operation = 'agent.publish'),
    idempotency_key VARCHAR(255) NOT NULL CHECK (length(idempotency_key) > 0),
    request_hash VARCHAR(71) NOT NULL CHECK (request_hash ~ '^sha256:[a-f0-9]{64}$'),
    result_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (principal, operation, idempotency_key),
    -- Claim first, then atomically create the result; no incomplete command may commit.
    CONSTRAINT fk_publication_command_result FOREIGN KEY (result_id)
        REFERENCES agent_publication(agent_version_id) DEFERRABLE INITIALLY DEFERRED
);

CREATE FUNCTION reject_publication_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'publication records are immutable';
END;
$$;

CREATE TRIGGER agent_artifact_document_immutable BEFORE UPDATE OR DELETE ON agent_artifact_document
    FOR EACH ROW EXECUTE FUNCTION reject_publication_mutation();
CREATE TRIGGER agent_publication_immutable BEFORE UPDATE OR DELETE ON agent_publication
    FOR EACH ROW EXECUTE FUNCTION reject_publication_mutation();
CREATE TRIGGER resource_command_immutable BEFORE UPDATE OR DELETE ON resource_command
    FOR EACH ROW EXECUTE FUNCTION reject_publication_mutation();
