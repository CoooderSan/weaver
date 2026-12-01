package io.ecochain.weaver.platform.application.publication;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.UUID;

/** Data-only management; these observations never create Runs or mark database readiness. */
public interface AgentHostGateway {
    JsonNode catalog(UUID runtimeId);
    Installation put(UUID runtimeId, String canonicalBundle);
    JsonNode get(UUID runtimeId, String canonicalBundle);
    record Installation(boolean created, JsonNode receipt) {}
}
