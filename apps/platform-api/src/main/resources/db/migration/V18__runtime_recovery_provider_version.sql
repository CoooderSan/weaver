-- Preserve the provider's monotonic recovery version across control-plane restarts.
-- A zero value is the compatibility marker for older hosts that do not publish one.
ALTER TABLE runtime_execution_recovery
    ADD COLUMN provider_state_version BIGINT NOT NULL DEFAULT 0;

ALTER TABLE runtime_execution_recovery
    ADD CONSTRAINT ck_runtime_recovery_provider_version
        CHECK (provider_state_version >= 0);

-- Keep the provider fence durable even when a recovery row is changed by a
-- maintenance/reconciliation statement outside JdbcPiRuntimeRecoveryRepository.
-- Zero is the legacy compatibility marker: it may advance to a positive
-- provider version, but a published positive version must never be downgraded.
CREATE OR REPLACE FUNCTION guard_runtime_execution_recovery_update()
RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF ROW(NEW.run_id,NEW.runtime_id,NEW.execution_id)
       IS DISTINCT FROM ROW(OLD.run_id,OLD.runtime_id,OLD.execution_id) THEN
        RAISE EXCEPTION 'runtime recovery identity is immutable';
    END IF;
    IF OLD.execution_accepted AND NOT NEW.execution_accepted THEN
        RAISE EXCEPTION 'runtime recovery acceptance cannot regress';
    END IF;
    IF NEW.observed_at < OLD.observed_at OR NEW.observed_cursor < OLD.observed_cursor
       OR NEW.state_version <> OLD.state_version + 1 THEN
        RAISE EXCEPTION 'runtime recovery observation must be monotonic';
    END IF;
    IF NEW.provider_state_version < OLD.provider_state_version THEN
        RAISE EXCEPTION 'runtime recovery provider version cannot regress';
    END IF;
    RETURN NEW;
END;
$$;
