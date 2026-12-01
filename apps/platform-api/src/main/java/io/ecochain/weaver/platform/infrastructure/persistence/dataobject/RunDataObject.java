package io.ecochain.weaver.platform.infrastructure.persistence.dataobject;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.databind.JsonNode;
import io.ecochain.weaver.platform.infrastructure.persistence.typehandler.JsonNodeTypeHandler;
import io.ecochain.weaver.platform.infrastructure.persistence.run.RunInputTypeHandler;

import java.time.OffsetDateTime;
import java.util.UUID;

@TableName(value = "platform_run", autoResultMap = true)
public class RunDataObject {
    @TableId
    private UUID id;
    private UUID deploymentRevisionId;
    private UUID agentVersionId;
    private UUID runtimeId;
    private String sessionId;
    private String status;
    @TableField(typeHandler = RunInputTypeHandler.class)
    private JsonNode input;
    @TableField(typeHandler = JsonNodeTypeHandler.class)
    private JsonNode result;
    private long stateVersion;
    private String leaseOwner;
    private Long fencingToken;
    private OffsetDateTime leaseExpiresAt;
    private OffsetDateTime createdAt;
    private OffsetDateTime updatedAt;

    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }
    public UUID getDeploymentRevisionId() { return deploymentRevisionId; }
    public void setDeploymentRevisionId(UUID value) { this.deploymentRevisionId = value; }
    public UUID getAgentVersionId() { return agentVersionId; }
    public void setAgentVersionId(UUID value) { this.agentVersionId = value; }
    public UUID getRuntimeId() { return runtimeId; }
    public void setRuntimeId(UUID value) { this.runtimeId = value; }
    public String getSessionId() { return sessionId; }
    public void setSessionId(String value) { this.sessionId = value; }
    public String getStatus() { return status; }
    public void setStatus(String value) { this.status = value; }
    public JsonNode getInput() { return input; }
    public void setInput(JsonNode value) { this.input = value; }
    public JsonNode getResult() { return result; }
    public void setResult(JsonNode value) { this.result = value; }
    public long getStateVersion() { return stateVersion; }
    public void setStateVersion(long value) { this.stateVersion = value; }
    public String getLeaseOwner() { return leaseOwner; }
    public void setLeaseOwner(String value) { this.leaseOwner = value; }
    public Long getFencingToken() { return fencingToken; }
    public void setFencingToken(Long value) { this.fencingToken = value; }
    public OffsetDateTime getLeaseExpiresAt() { return leaseExpiresAt; }
    public void setLeaseExpiresAt(OffsetDateTime value) { this.leaseExpiresAt = value; }
    public OffsetDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(OffsetDateTime value) { this.createdAt = value; }
    public OffsetDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(OffsetDateTime value) { this.updatedAt = value; }
}
