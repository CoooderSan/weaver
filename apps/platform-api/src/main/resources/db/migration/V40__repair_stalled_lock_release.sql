-- Older callbacks could reopen S2 as pending after it had already succeeded,
-- pointing last_ready_version at a later, obsolete build of S1. Serialize
-- with JdbcLockfileRepository and manual reissue for the whole Flyway transaction.
SELECT pg_advisory_xact_lock(32, 1);

WITH repaired AS (
    UPDATE lock_state AS s
       SET status = 'ready',
           content = v.content,
           last_ready_version = v.version,
           build_attempts = 0,
           last_failure_code = NULL,
           updated_at = clock_timestamp()
      FROM lock_version AS v
     WHERE s.id = 1 AND s.status = 'pending' AND s.state_digest = v.state_digest
    RETURNING s.state_digest, s.updated_at, v.version, v.image_ref
)
INSERT INTO lock_event (event_type, state_digest, payload, created_at)
SELECT 'lock.updated', state_digest, jsonb_build_object(
    'event', 'lock.updated',
    'stateDigest', state_digest,
    'lockVersion', version,
    'imageRef', image_ref,
    'at', to_char(updated_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')
), updated_at
FROM repaired;
