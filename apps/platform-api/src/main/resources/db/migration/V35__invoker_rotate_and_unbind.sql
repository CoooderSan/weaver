-- Rotate revokes previous credential hashes in place. The hash itself stays immutable.
-- Unbind deletes a grant row. Updates of a binding row stay forbidden so replay remains an insert.
ALTER TABLE invoker_credential
    ADD COLUMN revoked_at TIMESTAMPTZ;

CREATE OR REPLACE FUNCTION reject_invoker_credential_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'invoker credentials are immutable' USING ERRCODE = '23514';
    END IF;
    IF NEW.id IS DISTINCT FROM OLD.id
        OR NEW.invoker_id IS DISTINCT FROM OLD.invoker_id
        OR NEW.secret_hash IS DISTINCT FROM OLD.secret_hash
        OR NEW.created_at IS DISTINCT FROM OLD.created_at
        OR OLD.revoked_at IS NOT NULL
        OR NEW.revoked_at IS NULL THEN
        RAISE EXCEPTION 'invoker credentials are immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

DROP TRIGGER invoker_deployment_binding_immutable ON invoker_deployment_binding;

CREATE TRIGGER invoker_deployment_binding_no_update
    BEFORE UPDATE ON invoker_deployment_binding
    FOR EACH ROW EXECUTE FUNCTION reject_invoker_binding_mutation();
