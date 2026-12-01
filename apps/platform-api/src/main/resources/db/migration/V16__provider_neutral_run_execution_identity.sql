-- Provider-neutral execution identity. Legacy session_id remains compatibility-only.
ALTER TABLE platform_run ADD COLUMN execution_id VARCHAR(255);
ALTER TABLE platform_run ADD CONSTRAINT ck_platform_run_execution_id
    CHECK (execution_id IS NULL OR (execution_id <> '' AND execution_id !~ '[[:cntrl:]]'));
ALTER TABLE platform_run ADD CONSTRAINT ck_platform_run_identity_separation
    CHECK (NOT (session_id IS NOT NULL AND execution_id IS NOT NULL));
