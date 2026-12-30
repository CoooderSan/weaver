-- Each deployment uses its authorized business system scope. Run links are optional provenance.
CREATE TABLE dsp_record (
    system_id text NOT NULL,
    record_id text NOT NULL,
    input_text text NOT NULL,
    assumptions text,
    run_id text,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (system_id, record_id)
);

-- Each append is serialized on its own header. Occurrence time, if known, belongs
-- in the evidence, not in appended_at or the database-generated sequence.
CREATE TABLE dsp_record_event (
    system_id text NOT NULL,
    record_id text NOT NULL,
    event_key text NOT NULL,
    seq bigint GENERATED ALWAYS AS IDENTITY UNIQUE,
    run_id text,
    kind text NOT NULL CHECK (kind IN ('report', 'adoption', 'actual', 'correction', 'evidence')),
    content text NOT NULL,
    content_is_digest boolean NOT NULL DEFAULT false,
    calculation_id text,
    model_version text,
    candidate_id text,
    reference_key text,
    appended_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (system_id, record_id, event_key),
    FOREIGN KEY (system_id, record_id) REFERENCES dsp_record,
    CHECK (reference_key IS NULL OR btrim(reference_key) <> ''),
    CHECK (NOT content_is_digest OR (kind='report' AND content ~ '^[0-9a-f]{64}$')),
    CHECK (
        (kind='report' AND calculation_id IS NOT NULL AND model_version IS NOT NULL
            AND candidate_id IS NULL AND reference_key IS NULL)
        OR (kind='adoption' AND num_nonnulls(calculation_id, model_version, candidate_id) IN (0, 3))
        OR (kind='evidence' AND num_nonnulls(calculation_id, model_version, candidate_id)=0)
        OR (kind IN ('actual','correction') AND reference_key IS NOT NULL
            AND num_nonnulls(calculation_id, model_version, candidate_id)=0)
    )
);
CREATE INDEX dsp_record_events_in_order ON dsp_record_event (system_id, record_id, seq);
CREATE UNIQUE INDEX dsp_record_report_version
    ON dsp_record_event (system_id, record_id, calculation_id, model_version) WHERE kind='report';

-- All filter conditions must match the same candidate. Preserve ordering for
-- exact replay and content comparison on duplicate deliveries.
CREATE TABLE dsp_record_candidate (
    system_id text NOT NULL,
    record_id text NOT NULL,
    event_key text NOT NULL,
    position_no integer NOT NULL CHECK (position_no >= 0),
    candidate_id text NOT NULL,
    prediction text NOT NULL,
    recommended boolean NOT NULL,
    PRIMARY KEY (system_id, record_id, event_key, candidate_id),
    UNIQUE (system_id, record_id, event_key, position_no),
    FOREIGN KEY (system_id, record_id, event_key) REFERENCES dsp_record_event
);
CREATE INDEX dsp_candidate_lookup ON dsp_record_candidate (system_id, candidate_id, record_id);
