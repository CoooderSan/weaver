-- A RELEASED capability can be reacquired under the same run fence.  Make
-- that reacquisition a distinct durable generation so an old settlement
-- receipt cannot block the new UNKNOWN capability.
ALTER TABLE runtime_dispatch_capability
    ADD COLUMN dispatch_generation BIGINT NOT NULL DEFAULT 1
        CHECK (dispatch_generation > 0);

ALTER TABLE runtime_operator_settlement
    ADD COLUMN dispatch_generation BIGINT NOT NULL DEFAULT 1
        CHECK (dispatch_generation > 0);

ALTER TABLE runtime_operator_settlement
    DROP CONSTRAINT uq_runtime_operator_settlement_fence;

ALTER TABLE runtime_operator_settlement
    ADD CONSTRAINT uq_runtime_operator_settlement_generation
        UNIQUE (run_id, runtime_id, fencing_token, dispatch_generation);

ALTER TABLE runtime_operator_settlement
    ADD CONSTRAINT fk_runtime_operator_settlement_generation
        FOREIGN KEY (runtime_id, run_id, fencing_token)
        REFERENCES runtime_dispatch_capability(runtime_id, run_id, run_fencing_token);
