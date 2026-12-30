-- Read-only. One row per built version. Group retention by distinct image
-- digest, since two lock versions may produce identical bytes.
WITH versions AS (
    SELECT version, state_digest, image_ref, right(image_ref, 71) AS digest, created_at
    FROM lock_version
), images AS (
    SELECT digest, row_number() OVER (ORDER BY max(version) DESC) AS recency
    FROM versions GROUP BY digest
), generation AS (
    SELECT coalesce(max(id), 0) AS event_id FROM lock_event
)
SELECT v.version, v.state_digest, v.image_ref, v.digest, v.created_at,
       i.recency <= 3 AS protected_window,
       v.digest = right(current_image.image_ref, 71) AS protected_target,
       s.status, s.last_ready_version, generation.event_id
FROM versions v
JOIN images i USING (digest)
CROSS JOIN lock_state s
CROSS JOIN generation
LEFT JOIN lock_version current_image ON current_image.version = s.last_ready_version
WHERE s.id = 1
ORDER BY v.version DESC;
