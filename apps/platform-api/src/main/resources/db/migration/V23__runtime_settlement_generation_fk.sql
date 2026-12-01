-- Keep an immutable identity for every generation of the mutable capability
-- row. Historical RELEASED receipts must remain valid after reacquisition
-- advances runtime_dispatch_capability.dispatch_generation.
-- Serialize the backfill and trigger installation against capability writes.
-- SHARE ROW EXCLUSIVE conflicts with the ROW EXCLUSIVE locks taken by INSERT
-- and UPDATE, so no write can slip between the snapshot and trigger creation.
LOCK TABLE runtime_dispatch_capability IN SHARE ROW EXCLUSIVE MODE;

CREATE TABLE runtime_dispatch_capability_generation (
    runtime_id UUID NOT NULL,
    run_id UUID NOT NULL,
    run_fencing_token BIGINT NOT NULL,
    dispatch_generation BIGINT NOT NULL CHECK (dispatch_generation > 0),
    PRIMARY KEY (runtime_id, run_id, run_fencing_token, dispatch_generation),
    CONSTRAINT fk_runtime_dispatch_capability_generation_capability
        FOREIGN KEY (runtime_id, run_id, run_fencing_token)
        REFERENCES runtime_dispatch_capability(runtime_id, run_id, run_fencing_token)
        ON DELETE CASCADE
);

-- A settlement is valid only for a generation in the contiguous history of
-- its capability.  V20's legacy FK checked the fence but not generation, so
-- reject any pre-existing out-of-range receipt instead of legitimizing it.
DO $$
BEGIN
    IF EXISTS (
        SELECT 1
        FROM runtime_operator_settlement settlement
        JOIN runtime_dispatch_capability capability
          ON capability.runtime_id = settlement.runtime_id
         AND capability.run_id = settlement.run_id
         AND capability.run_fencing_token = settlement.fencing_token
        WHERE settlement.dispatch_generation < 1
           OR settlement.dispatch_generation > capability.dispatch_generation
    ) THEN
        RAISE EXCEPTION 'runtime settlement contains generation outside capability history';
    END IF;
END;
$$;

-- Rebuild the contiguous generation history. This preserves receipts from
-- earlier reacquisitions while ensuring arbitrary legacy values are never
-- promoted into the trusted ledger.
INSERT INTO runtime_dispatch_capability_generation
    (runtime_id, run_id, run_fencing_token, dispatch_generation)
SELECT capability.runtime_id, capability.run_id, capability.run_fencing_token,
       generation.dispatch_generation
FROM runtime_dispatch_capability capability
CROSS JOIN LATERAL generate_series(1, capability.dispatch_generation) AS generation(dispatch_generation);

CREATE OR REPLACE FUNCTION remember_runtime_dispatch_capability_generation()
RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO runtime_dispatch_capability_generation
        (runtime_id, run_id, run_fencing_token, dispatch_generation)
    VALUES (NEW.runtime_id, NEW.run_id, NEW.run_fencing_token, NEW.dispatch_generation)
    ON CONFLICT DO NOTHING;
    RETURN NEW;
END;
$$;

CREATE TRIGGER runtime_dispatch_capability_generation_history
AFTER INSERT OR UPDATE OF dispatch_generation ON runtime_dispatch_capability
FOR EACH ROW EXECUTE FUNCTION remember_runtime_dispatch_capability_generation();

ALTER TABLE runtime_operator_settlement
    DROP CONSTRAINT fk_runtime_operator_settlement_generation;

ALTER TABLE runtime_operator_settlement
    ADD CONSTRAINT fk_runtime_operator_settlement_generation
        FOREIGN KEY (runtime_id, run_id, fencing_token, dispatch_generation)
        REFERENCES runtime_dispatch_capability_generation(
            runtime_id, run_id, run_fencing_token, dispatch_generation);
