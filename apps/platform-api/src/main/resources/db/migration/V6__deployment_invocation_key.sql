CREATE TABLE deployment_invocation_key (
    deployment_id UUID PRIMARY KEY REFERENCES deployment(id),
    invocation_key VARCHAR(64) NOT NULL UNIQUE
        CHECK (invocation_key ~ '^[a-z][a-z0-9-]{2,63}$'),
    created_at TIMESTAMPTZ NOT NULL
);

CREATE FUNCTION reject_invocation_key_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'deployment invocation bindings are immutable' USING ERRCODE = '23514';
END;
$$;

CREATE TRIGGER deployment_invocation_key_immutable
    BEFORE UPDATE OR DELETE ON deployment_invocation_key
    FOR EACH ROW EXECUTE FUNCTION reject_invocation_key_mutation();
