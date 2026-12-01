-- Weaver lockfile 环境真相：当前状态与成功构建的 lockVersion 分离
-- lock_event 独立于 outbox_event，避免 RunDispatcher 领到未知类型后重试卡死

CREATE SEQUENCE lock_version_seq AS BIGINT START WITH 1 INCREMENT BY 1;

CREATE TABLE lock_contribution (
    -- 单调 id 保证「先登记者优先」，避免同毫秒 created_at 被 source_kind 字母序打乱
    id BIGSERIAL NOT NULL UNIQUE,
    source_kind VARCHAR(32) NOT NULL CHECK (source_kind IN ('platform', 'agent-version')),
    source_id VARCHAR(160) NOT NULL CHECK (length(source_id) BETWEEN 1 AND 160),
    version VARCHAR(100) NOT NULL CHECK (length(version) BETWEEN 1 AND 100),
    lockfile_text TEXT NOT NULL CHECK (octet_length(lockfile_text) BETWEEN 1 AND 4194304),
    contribution_digest VARCHAR(71) NOT NULL CHECK (contribution_digest ~ '^sha256:[a-f0-9]{64}$'),
    created_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (source_kind, source_id, version)
);

-- 每个出现过的 stateDigest 保留 content，供构建期间漂移后仍能落 ready 版本
CREATE TABLE lock_snapshot (
    state_digest VARCHAR(71) PRIMARY KEY CHECK (state_digest ~ '^sha256:[a-f0-9]{64}$'),
    content TEXT NOT NULL CHECK (octet_length(content) BETWEEN 1 AND 4194304),
    created_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE lock_version (
    version BIGINT PRIMARY KEY,
    state_digest VARCHAR(71) NOT NULL UNIQUE CHECK (state_digest ~ '^sha256:[a-f0-9]{64}$'),
    content TEXT NOT NULL CHECK (octet_length(content) BETWEEN 1 AND 4194304),
    image_ref TEXT NOT NULL CHECK (image_ref ~ '.+@sha256:[a-f0-9]{64}$'),
    created_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE lock_state (
    id SMALLINT PRIMARY KEY CHECK (id = 1),
    state_digest VARCHAR(71) NOT NULL CHECK (state_digest ~ '^sha256:[a-f0-9]{64}$'),
    content TEXT NOT NULL CHECK (octet_length(content) BETWEEN 1 AND 4194304),
    status VARCHAR(16) NOT NULL CHECK (status IN ('pending', 'building', 'ready', 'failed')),
    last_ready_version BIGINT REFERENCES lock_version (version),
    build_attempts INTEGER NOT NULL CHECK (build_attempts >= 0),
    last_failure_code VARCHAR(32) CHECK (last_failure_code IN (
        'BUILD_FAILED', 'PUSH_FAILED', 'ROLL_TIMEOUT', 'DRAIN_TIMEOUT')),
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE lock_event (
    id BIGSERIAL PRIMARY KEY,
    event_type VARCHAR(32) NOT NULL CHECK (event_type IN ('lock.changed', 'lock.updated')),
    state_digest VARCHAR(71) NOT NULL CHECK (state_digest ~ '^sha256:[a-f0-9]{64}$'),
    payload JSONB NOT NULL CHECK (jsonb_typeof(payload) = 'object'),
    created_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX ix_lock_event_id ON lock_event (id);

CREATE FUNCTION reject_lockfile_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'lockfile records are immutable';
END;
$$;

CREATE TRIGGER lock_contribution_immutable
    BEFORE UPDATE OR DELETE ON lock_contribution
    FOR EACH ROW EXECUTE FUNCTION reject_lockfile_mutation();

CREATE TRIGGER lock_snapshot_immutable
    BEFORE UPDATE OR DELETE ON lock_snapshot
    FOR EACH ROW EXECUTE FUNCTION reject_lockfile_mutation();

CREATE TRIGGER lock_version_immutable
    BEFORE UPDATE OR DELETE ON lock_version
    FOR EACH ROW EXECUTE FUNCTION reject_lockfile_mutation();

CREATE TRIGGER lock_event_immutable
    BEFORE UPDATE OR DELETE ON lock_event
    FOR EACH ROW EXECUTE FUNCTION reject_lockfile_mutation();
