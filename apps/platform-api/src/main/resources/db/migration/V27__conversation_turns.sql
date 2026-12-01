-- Conversation aggregate for platform-managed multi-turn sessions (proposal §5.1).
-- The conversation freezes the deployment revision at creation time; turns map 1:1 to Runs.
CREATE TABLE conversation (
    id UUID PRIMARY KEY,
    deployment_id UUID NOT NULL REFERENCES deployment(id),
    deployment_revision_id UUID NOT NULL,
    agent_version_id UUID NOT NULL,
    runtime_id UUID NOT NULL,
    created_by VARCHAR(255) NOT NULL CHECK (length(created_by) > 0),
    create_key VARCHAR(255) NOT NULL CHECK (length(create_key) > 0),
    create_hash VARCHAR(71) NOT NULL CHECK (create_hash ~ '^sha256:[a-f0-9]{64}$'),
    status VARCHAR(16) NOT NULL CHECK (status IN ('ACTIVE', 'IDLE', 'CLOSED')),
    created_at TIMESTAMPTZ NOT NULL,
    last_active_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_conversation_create_idempotency UNIQUE (created_by, create_key),
    CONSTRAINT fk_conversation_revision
        FOREIGN KEY (deployment_revision_id, agent_version_id, runtime_id)
        REFERENCES deployment_revision(id, agent_version_id, runtime_id)
);
CREATE INDEX ix_conversation_page ON conversation(created_at DESC, id DESC);
CREATE INDEX ix_conversation_deployment ON conversation(deployment_id, created_at DESC);

-- One turn per submission. Sequential identity is (conversation_id, seq);
-- request_id carries the caller's idempotency key and is unique per conversation.
CREATE TABLE conversation_turn (
    id UUID PRIMARY KEY,
    conversation_id UUID NOT NULL REFERENCES conversation(id),
    seq BIGINT NOT NULL CHECK (seq BETWEEN 1 AND 9007199254740991),
    run_id UUID NOT NULL REFERENCES platform_run(id),
    request_id VARCHAR(255) NOT NULL CHECK (length(request_id) > 0),
    request_hash VARCHAR(71) NOT NULL CHECK (request_hash ~ '^sha256:[a-f0-9]{64}$'),
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_conversation_turn_seq UNIQUE (conversation_id, seq),
    CONSTRAINT uq_conversation_turn_request UNIQUE (conversation_id, request_id),
    CONSTRAINT uq_conversation_turn_run UNIQUE (run_id)
);
CREATE INDEX ix_conversation_turn_page ON conversation_turn(conversation_id, seq);

-- Run lineage keeps the conversation and turn it belongs to. Nullable so that
-- existing one-shot Runs remain valid without backfill.
ALTER TABLE platform_run ADD COLUMN conversation_id UUID REFERENCES conversation(id);
ALTER TABLE platform_run ADD COLUMN turn_seq BIGINT;
CREATE UNIQUE INDEX ux_platform_run_conversation_turn
    ON platform_run(conversation_id, turn_seq) WHERE conversation_id IS NOT NULL;
