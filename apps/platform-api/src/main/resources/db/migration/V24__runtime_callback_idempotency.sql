-- Optional Runtime callback operation identity. Legacy callbacks without an
-- Idempotency-Key remain valid; keyed retries are durable and provider-neutral.
CREATE TABLE runtime_callback_command (
    run_id UUID NOT NULL REFERENCES platform_run(id),
    operation VARCHAR(16) NOT NULL CHECK (operation IN ('events', 'result')),
    idempotency_key VARCHAR(255) NOT NULL CHECK (length(idempotency_key) > 0),
    request_hash VARCHAR(71) NOT NULL CHECK (request_hash ~ '^sha256:[a-f0-9]{64}$'),
    created_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (run_id, operation, idempotency_key)
);
