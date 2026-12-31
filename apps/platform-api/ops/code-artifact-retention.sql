-- Advisory inventory only. Run with a read-only PostgreSQL account, one database at a time.
-- A row with zero execution references still needs an operator review of approval,
-- checkpoint, rollback and external registry pins. Never delete from this report.
-- Group by downloaded bytes across every runtime and every publication of the bundle.
WITH published AS (
    SELECT p.agent_version_id, p.runtime_id,
           d.document_canonical::json #>> '{codeArtifact,digest}' AS bundle
    FROM agent_publication p
    JOIN agent_artifact_document d ON d.digest = p.artifact_digest
), refs AS (
    SELECT p.bundle, p.agent_version_id, p.runtime_id,
           EXISTS (
               SELECT 1 FROM deployment_revision dr
               JOIN deployment d ON d.active_revision_id = dr.id
               WHERE dr.agent_version_id = p.agent_version_id
           ) AS active,
           EXISTS (
               SELECT 1 FROM deployment_admission_bundle b
               JOIN deployment_admission_job j ON j.revision_id = b.revision_id
               WHERE b.agent_version_id = p.agent_version_id
                 AND j.status IN ('READY', 'PENDING', 'UNKNOWN')
           ) AS admission,
           EXISTS (
               SELECT 1 FROM conversation c
               WHERE c.agent_version_id = p.agent_version_id AND c.status <> 'CLOSED'
           ) AS resumable,
           EXISTS (
               SELECT 1 FROM platform_run r
               LEFT JOIN runtime_execution_recovery x ON x.run_id = r.id
               WHERE r.agent_version_id = p.agent_version_id
                 AND (r.status NOT IN ('SUCCEEDED', 'FAILED', 'CANCELLED')
                      OR x.terminal_signal IN ('NONE', 'AMBIGUOUS'))
           ) AS in_flight
    FROM published p WHERE p.bundle IS NOT NULL
)
SELECT bundle, count(*) AS published_versions, count(DISTINCT runtime_id) AS runtime_count,
       bool_or(active) AS active, bool_or(admission) AS admission,
       bool_or(resumable) AS resumable, bool_or(in_flight) AS in_flight,
       CASE WHEN bool_or(active OR admission OR resumable OR in_flight)
            THEN 'RETAIN' ELSE 'REVIEW_EXTERNAL_PINS' END AS recommendation
FROM refs GROUP BY bundle ORDER BY bundle;
