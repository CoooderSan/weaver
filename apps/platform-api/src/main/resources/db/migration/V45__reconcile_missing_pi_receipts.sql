-- Stop legacy workers/hosts before upgrading. Never promote a local-only receipt.
-- The admission worker validates the frozen bundle and current authority, then
-- performs GET/PUT against the upgraded Host before restoring READY.
UPDATE deployment_admission_job j
SET status = 'PENDING', receipt_canonical = NULL, cycle_attempts = 0,
    available_at = clock_timestamp(), observed_at = clock_timestamp(),
    lease_owner = NULL, lease_expires_at = NULL, fencing_token = fencing_token + 1,
    reason_code = NULL
FROM deployment_admission_bundle b
JOIN runtime_registration r ON r.id = b.runtime_id
LEFT JOIN runtime_host_lineage l ON l.runtime_id = b.runtime_id
LEFT JOIN runtime_execution_binding e ON e.deployment_revision_id = b.revision_id
WHERE j.revision_id = b.revision_id AND j.status = 'READY'
  AND (e.provider LIKE 'pi%' OR
       (e.provider IS NULL AND (l.runtime_id IS NOT NULL OR r.adapter_version LIKE 'pi%')))
  AND NOT EXISTS (
      SELECT 1 FROM runtime_host_admission_receipt h
      WHERE h.runtime_id = b.runtime_id AND h.deployment_revision_id = b.revision_id
  );
