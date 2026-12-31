-- Manual psql operation. See tools/agent-artifact-ops/README.md.
-- The caller must verify the remote image and acquire a retention pin first.
-- No registry access, rebuilding, or mutation of immutable history here.
\set ON_ERROR_STOP on
BEGIN;
SET LOCAL lock_timeout = '5s';
SELECT pg_advisory_xact_lock(32, 1);
CREATE TEMP TABLE restore_request ON COMMIT DROP AS
SELECT :'expected_event'::bigint AS expected_event,
       :'expected_version'::bigint AS expected_version,
       :'target_version'::bigint AS target_version,
       :'verified_image_ref'::text AS verified_image_ref;

DO $body$
DECLARE
    request restore_request%ROWTYPE;
    observed lock_state%ROWTYPE;
    target lock_version%ROWTYPE;
    latest_event bigint;
    changed_at timestamptz;
BEGIN
    SELECT * INTO STRICT request FROM restore_request;
    SELECT * INTO STRICT observed FROM lock_state WHERE id = 1 FOR UPDATE;
    SELECT * INTO STRICT target FROM lock_version WHERE version = request.target_version;
    IF target.image_ref <> request.verified_image_ref THEN
        RAISE EXCEPTION 'verified image does not match recorded version';
    END IF;
    IF observed.status <> 'ready' THEN
        RAISE EXCEPTION 'target is not settled';
    END IF;
    IF observed.last_ready_version = target.version AND observed.state_digest = target.state_digest THEN
        RAISE NOTICE 'version already selected';
        RETURN;
    END IF;
    SELECT coalesce(max(id), 0) INTO latest_event FROM lock_event;
    IF observed.last_ready_version IS DISTINCT FROM request.expected_version
       OR latest_event <> request.expected_event THEN
        RAISE EXCEPTION 'release changed, review current generation before retry';
    END IF;
    changed_at := clock_timestamp();
    UPDATE lock_state
       SET state_digest = target.state_digest, content = target.content,
           last_ready_version = target.version, build_attempts = 0,
           last_failure_code = NULL, updated_at = changed_at
     WHERE id = 1;
    INSERT INTO lock_event (event_type, state_digest, payload, created_at)
    VALUES ('lock.updated', target.state_digest, jsonb_build_object(
        'event', 'lock.updated', 'stateDigest', target.state_digest,
        'lockVersion', target.version, 'imageRef', target.image_ref,
        'at', to_char(changed_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
        'previousVersion', observed.last_ready_version, 'requestedBy', session_user,
        'previousEvent', latest_event, 'operation', 'manual-reissue'
    ), changed_at);
END
$body$;
COMMIT;
