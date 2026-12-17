-- Disable keeps the credential hash so enable can accept the same secret.
-- Delete is a list-excluding timestamp: the row stays for stored Run caller evidence.
ALTER TABLE invoker
    ADD COLUMN disabled_at TIMESTAMPTZ,
    ADD COLUMN deleted_at TIMESTAMPTZ;

CREATE INDEX invoker_visible_created_idx
    ON invoker (created_at DESC, id DESC)
    WHERE deleted_at IS NULL;
