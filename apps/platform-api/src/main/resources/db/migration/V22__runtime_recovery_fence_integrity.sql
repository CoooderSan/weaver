-- Preserve upgrade compatibility for any pre-V21 recovery rows while making
-- every new or updated observation carry a complete dispatch authority.
-- NOT VALID still enforces the check for new writes; operators can validate
-- it after quarantining legacy rows that predate capability generations.
ALTER TABLE runtime_execution_recovery
    ADD CONSTRAINT ck_runtime_recovery_complete_dispatch_fence
        CHECK (run_fencing_token IS NOT NULL
            AND admission_fencing_token IS NOT NULL
            AND dispatch_generation IS NOT NULL) NOT VALID;

