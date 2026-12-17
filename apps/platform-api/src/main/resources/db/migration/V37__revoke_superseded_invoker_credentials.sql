-- Keep the same credential that the current-credential hint selects.
WITH ranked AS (
    SELECT id, row_number() OVER (PARTITION BY invoker_id ORDER BY created_at DESC, id DESC) AS position
    FROM invoker_credential
    WHERE revoked_at IS NULL
)
UPDATE invoker_credential AS credential
SET revoked_at = CURRENT_TIMESTAMP
FROM ranked
WHERE credential.id = ranked.id AND ranked.position > 1;
