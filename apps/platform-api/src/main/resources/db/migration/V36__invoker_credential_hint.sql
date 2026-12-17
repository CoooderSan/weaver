ALTER TABLE invoker_credential
    ADD COLUMN secret_last4 CHAR(4) CHECK (secret_last4 ~ '^[a-f0-9]{4}$');

CREATE INDEX invoker_credential_active_latest
    ON invoker_credential (invoker_id, created_at DESC, id DESC)
    WHERE revoked_at IS NULL;

CREATE OR REPLACE FUNCTION reject_invoker_credential_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'invoker credentials are immutable' USING ERRCODE = '23514';
    END IF;
    IF NEW.id IS DISTINCT FROM OLD.id
        OR NEW.invoker_id IS DISTINCT FROM OLD.invoker_id
        OR NEW.secret_hash IS DISTINCT FROM OLD.secret_hash
        OR NEW.secret_last4 IS DISTINCT FROM OLD.secret_last4
        OR NEW.created_at IS DISTINCT FROM OLD.created_at
        OR OLD.revoked_at IS NOT NULL
        OR NEW.revoked_at IS NULL THEN
        RAISE EXCEPTION 'invoker credentials are immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
