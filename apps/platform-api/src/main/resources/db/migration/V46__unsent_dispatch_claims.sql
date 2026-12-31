-- Only claims made by the new dispatcher have proof of non-submission.
CREATE TABLE runtime_unsent_claim (
    run_id UUID NOT NULL REFERENCES platform_run(id) ON DELETE CASCADE,
    run_fencing_token BIGINT NOT NULL,
    PRIMARY KEY (run_id, run_fencing_token)
);
-- Consume proof in the same transaction as capability creation, including
-- when a previous platform binary processes a new claim during an upgrade.
CREATE FUNCTION consume_unsent_claim() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    DELETE FROM runtime_unsent_claim WHERE run_id=NEW.run_id AND run_fencing_token=NEW.run_fencing_token;
    RETURN NEW;
END;
$$;
CREATE TRIGGER consume_unsent_claim AFTER INSERT ON runtime_dispatch_capability
FOR EACH ROW EXECUTE FUNCTION consume_unsent_claim();
