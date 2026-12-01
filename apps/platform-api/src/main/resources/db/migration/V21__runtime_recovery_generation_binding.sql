ALTER TABLE runtime_execution_recovery
    ADD COLUMN dispatch_generation BIGINT,
    ADD COLUMN run_fencing_token BIGINT,
    ADD COLUMN admission_fencing_token BIGINT;

CREATE INDEX ix_runtime_execution_recovery_dispatch_generation
    ON runtime_execution_recovery(run_id, runtime_id, run_fencing_token, dispatch_generation);
