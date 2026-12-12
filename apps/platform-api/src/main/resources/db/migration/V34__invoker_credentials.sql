-- Invoker identity and hashed credentials for Issue #22 knife 2.
-- Secrets are never stored. Invocation keys remain a deployment address, not a credential.
CREATE TABLE invoker (
    id UUID PRIMARY KEY,
    subject VARCHAR(128) NOT NULL
        CHECK (char_length(subject) BETWEEN 1 AND 128 AND subject !~ '[[:cntrl:]]'),
    created_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE invoker_credential (
    id UUID PRIMARY KEY,
    invoker_id UUID NOT NULL REFERENCES invoker(id),
    secret_hash VARCHAR(64) NOT NULL UNIQUE
        CHECK (secret_hash ~ '^[a-f0-9]{64}$'),
    created_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE invoker_deployment_binding (
    invoker_id UUID NOT NULL REFERENCES invoker(id),
    deployment_id UUID NOT NULL REFERENCES deployment(id),
    created_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (invoker_id, deployment_id)
);

CREATE FUNCTION reject_invoker_binding_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'invoker deployment bindings are immutable' USING ERRCODE = '23514';
END;
$$;

CREATE TRIGGER invoker_deployment_binding_immutable
    BEFORE UPDATE OR DELETE ON invoker_deployment_binding
    FOR EACH ROW EXECUTE FUNCTION reject_invoker_binding_mutation();

CREATE FUNCTION reject_invoker_credential_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'invoker credentials are immutable' USING ERRCODE = '23514';
END;
$$;

CREATE TRIGGER invoker_credential_immutable
    BEFORE UPDATE OR DELETE ON invoker_credential
    FOR EACH ROW EXECUTE FUNCTION reject_invoker_credential_mutation();
