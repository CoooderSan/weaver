-- Key call history lists Runs by the caller id stored in non-secret evidence.
-- The expression index keeps that read off a full evidence scan. Secrets are not stored here.
CREATE INDEX run_caller_evidence_invoker_id_idx
    ON run_caller_evidence ((evidence->>'invokerId'))
    WHERE evidence->>'invokerId' IS NOT NULL;
