package io.ecochain.weaver.platform.infrastructure.persistence.dataobject;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.databind.JsonNode;
import io.ecochain.weaver.platform.infrastructure.persistence.typehandler.JsonNodeTypeHandler;

import java.time.OffsetDateTime;
import java.util.UUID;

@TableName(value = "agent_version", autoResultMap = true)
public class AgentVersionDataObject {
    @TableId
    private UUID id;
    private UUID agentId;
    private String version;
    private String artifactUri;
    private String digest;
    @TableField(typeHandler = JsonNodeTypeHandler.class)
    private JsonNode manifest;
    private OffsetDateTime createdAt;

    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }
    public UUID getAgentId() { return agentId; }
    public void setAgentId(UUID agentId) { this.agentId = agentId; }
    public String getVersion() { return version; }
    public void setVersion(String version) { this.version = version; }
    public String getArtifactUri() { return artifactUri; }
    public void setArtifactUri(String artifactUri) { this.artifactUri = artifactUri; }
    public String getDigest() { return digest; }
    public void setDigest(String digest) { this.digest = digest; }
    public JsonNode getManifest() { return manifest; }
    public void setManifest(JsonNode manifest) { this.manifest = manifest; }
    public OffsetDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(OffsetDateTime createdAt) { this.createdAt = createdAt; }
}
