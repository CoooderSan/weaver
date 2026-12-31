-- Preserve the original immutable snapshot. Only a regenerated serialization
-- of the same semantic digest needs a separate record for late callbacks.
CREATE TABLE lock_snapshot_repair (
    state_digest VARCHAR(71) PRIMARY KEY REFERENCES lock_snapshot(state_digest),
    content TEXT NOT NULL CHECK (octet_length(content) BETWEEN 1 AND 4194304),
    created_at TIMESTAMPTZ NOT NULL
);

CREATE TRIGGER lock_snapshot_repair_immutable
    BEFORE UPDATE OR DELETE ON lock_snapshot_repair
    FOR EACH ROW EXECUTE FUNCTION reject_lockfile_mutation();
