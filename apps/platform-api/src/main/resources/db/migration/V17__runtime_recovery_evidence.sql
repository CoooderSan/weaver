ALTER TABLE runtime_execution_recovery
    ADD COLUMN evidence_digest VARCHAR(71),
    ADD COLUMN uncertainty_reason VARCHAR(64),
    ADD COLUMN observed_cursor BIGINT NOT NULL DEFAULT -1,
    ADD COLUMN state_version BIGINT NOT NULL DEFAULT 0;

ALTER TABLE runtime_execution_recovery
    ADD CONSTRAINT ck_runtime_recovery_evidence_digest
        CHECK (evidence_digest IS NULL OR evidence_digest ~ '^sha256:[a-f0-9]{64}$'),
    ADD CONSTRAINT ck_runtime_recovery_uncertainty
        CHECK (uncertainty_reason IS NULL OR uncertainty_reason ~ '^[a-z][a-z0-9-]{0,63}$'),
    ADD CONSTRAINT ck_runtime_recovery_cursor CHECK (observed_cursor >= -1),
    ADD CONSTRAINT ck_runtime_recovery_version CHECK (state_version >= 0);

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
    RETURN NEW;
END;
$$;

CREATE TRIGGER runtime_execution_recovery_update_guard
BEFORE UPDATE ON runtime_execution_recovery
FOR EACH ROW EXECUTE FUNCTION guard_runtime_execution_recovery_update();
