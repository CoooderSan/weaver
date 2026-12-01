-- Descending keyset and common equality-filter prefixes; existing dispatch index stays separate.
CREATE INDEX ix_platform_run_catalog ON platform_run(created_at DESC, id DESC);
CREATE INDEX ix_platform_run_catalog_status ON platform_run(status, created_at DESC, id DESC);
CREATE INDEX ix_platform_run_catalog_runtime ON platform_run(runtime_id, created_at DESC, id DESC);
CREATE INDEX ix_platform_run_catalog_revision ON platform_run(deployment_revision_id, created_at DESC, id DESC);
CREATE INDEX ix_platform_run_catalog_version ON platform_run(agent_version_id, created_at DESC, id DESC);
