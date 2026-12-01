-- Companion tables for weaver-000062 remote MCP mount.
-- Kept separate from deployment_revision.configuration so exact-4 policy JSON stays untouched
-- and positional INSERT fixtures in tests remain valid.

CREATE TABLE deployment_revision_mcp_servers (
    revision_id UUID PRIMARY KEY REFERENCES deployment_revision(id),
    mcp_servers JSONB NOT NULL CHECK (jsonb_typeof(mcp_servers) = 'array'),
    created_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE agent_version_remote_mcp_slots (
    agent_version_id UUID PRIMARY KEY REFERENCES agent_version(id),
    slots JSONB NOT NULL CHECK (jsonb_typeof(slots) = 'array'),
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

-- Revision mcpServers are write-once with the immutable Revision.
CREATE FUNCTION reject_revision_mcp_servers_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'deployment revision mcpServers rows are immutable';
END;
$$;

CREATE TRIGGER deployment_revision_mcp_servers_immutable
BEFORE UPDATE OR DELETE ON deployment_revision_mcp_servers
FOR EACH ROW EXECUTE FUNCTION reject_revision_mcp_servers_mutation();
