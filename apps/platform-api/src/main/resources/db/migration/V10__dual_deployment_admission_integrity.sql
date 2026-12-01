-- A deployment command is complete only with exactly one trusted admission record.
-- Host-managed deployments use deployment_admission_bundle. It remains immutable after commit.
ALTER TABLE deployment_command DROP CONSTRAINT deployment_command_result_id_fkey;
ALTER TABLE deployment_command ADD CONSTRAINT deployment_command_result_id_fkey
    FOREIGN KEY(result_id) REFERENCES deployment(id) DEFERRABLE INITIALLY DEFERRED;

CREATE FUNCTION ensure_deployment_command_admission() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    admission_count INTEGER;
BEGIN
    SELECT (CASE WHEN EXISTS (
        SELECT 1 FROM deployment_admission_bundle WHERE deployment_id=NEW.result_id
    ) THEN 1 ELSE 0 END) INTO admission_count;
    IF admission_count <> 1 THEN
        RAISE EXCEPTION 'deployment command requires exactly one admission record';
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER deployment_command_admission_complete
AFTER INSERT OR UPDATE ON deployment_command
DEFERRABLE INITIALLY DEFERRED
FOR EACH ROW EXECUTE FUNCTION ensure_deployment_command_admission();

CREATE FUNCTION ensure_deployment_admission_exclusive() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    admission_count INTEGER;
BEGIN
    SELECT (CASE WHEN EXISTS (
        SELECT 1 FROM deployment_admission_bundle WHERE deployment_id=NEW.deployment_id
    ) THEN 1 ELSE 0 END) INTO admission_count;
    IF admission_count > 1 THEN
        RAISE EXCEPTION 'deployment cannot have multiple admission records';
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER host_deployment_admission_exclusive
AFTER INSERT ON deployment_admission_bundle
DEFERRABLE INITIALLY DEFERRED
FOR EACH ROW EXECUTE FUNCTION ensure_deployment_admission_exclusive();

CREATE OR REPLACE FUNCTION protect_managed_runtime_endpoint() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.endpoint IS DISTINCT FROM OLD.endpoint AND (
        EXISTS (SELECT 1 FROM deployment_admission_bundle WHERE runtime_id=OLD.id)
    ) THEN
        RAISE EXCEPTION 'managed runtime endpoint is immutable';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION protect_managed_revision() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM deployment_admission_bundle WHERE revision_id=OLD.id) THEN
        RAISE EXCEPTION 'managed deployment revision is immutable';
    END IF;
    IF TG_OP = 'DELETE' THEN RETURN OLD; END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION protect_managed_deployment_selection() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.active_revision_id IS DISTINCT FROM OLD.active_revision_id AND (
        EXISTS (SELECT 1 FROM deployment_admission_bundle
                WHERE revision_id IN (OLD.active_revision_id, NEW.active_revision_id))) THEN
        RAISE EXCEPTION 'managed deployment active revision is immutable';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER managed_deployment_selection_immutable BEFORE UPDATE ON deployment
FOR EACH ROW EXECUTE FUNCTION protect_managed_deployment_selection();
