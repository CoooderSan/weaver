-- Release-scoped readiness for ephemeral execution surfaces (proposal §M0).
-- Host lineage still travels in the admission receipt as evidence, but READY is
-- anchored to the immutable release tuple so a replacement pod inherits it.
CREATE TABLE runtime_release_readiness (
    runtime_release_digest VARCHAR(71) NOT NULL CHECK (runtime_release_digest ~ '^sha256:[a-f0-9]{64}$'),
    artifact_digest VARCHAR(71) NOT NULL CHECK (artifact_digest ~ '^sha256:[a-f0-9]{64}$'),
    receipt_digest VARCHAR(71) NOT NULL CHECK (receipt_digest ~ '^sha256:[a-f0-9]{64}$'),
    ready_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (runtime_release_digest, artifact_digest)
);
