package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.domain.model.Run;
import io.ecochain.weaver.platform.infrastructure.json.RunInputJson;

/** Shared response for UUID creation, key creation and polling. */
final class RunProjection {
    private RunProjection() {}
    static ApiDtos.RunResponse project(Run value, JsonNode result, ObjectMapper json) {
        try {
            return new ApiDtos.RunResponse(value.id(), value.deploymentRevisionId(), value.agentVersionId(), value.runtimeId(),
                    value.sessionId(), value.status().name().toLowerCase(java.util.Locale.ROOT), RunInputJson.reader(json).readTree(value.inputJson()),
                    result, value.createdAt(), value.updatedAt());
        } catch (java.io.IOException failure) {
            throw new IllegalStateException("stored JSON is invalid", failure);
        }
    }
}
