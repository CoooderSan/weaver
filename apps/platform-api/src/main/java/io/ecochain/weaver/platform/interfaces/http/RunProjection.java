package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.application.invocation.InvokerRunOutcome;
import io.ecochain.weaver.platform.domain.model.Run;
import io.ecochain.weaver.platform.domain.repository.RunCallerEvidenceRepository.Invocation;
import io.ecochain.weaver.platform.infrastructure.json.RunInputJson;

import java.util.Locale;

/** Shared response for UUID creation, key creation and polling. */
final class RunProjection {
    private RunProjection() {}
    static ApiDtos.RunResponse project(Run value, JsonNode result, ObjectMapper json) {
        return project(value, result, null, json);
    }

    static ApiDtos.RunResponse project(Run value, JsonNode result, Invocation invocation, ObjectMapper json) {
        String status = value.status().name().toLowerCase(Locale.ROOT);
        boolean attributed = invocation != null && invocation.invokerId() != null;
        var caller = attributed ? new ApiDtos.RunKeyCaller(invocation.invokerId(), invocation.invokerSubject()) : null;
        String outcome = invocation == null ? null : InvokerRunOutcome.forRun(attributed, invocation.decision(), status);
        try {
            return new ApiDtos.RunResponse(value.id(), value.deploymentRevisionId(), value.agentVersionId(), value.runtimeId(),
                    value.sessionId(), status, RunInputJson.reader(json).readTree(value.inputJson()),
                    result, value.createdAt(), value.updatedAt(), outcome, caller);
        } catch (java.io.IOException failure) {
            throw new IllegalStateException("stored JSON is invalid", failure);
        }
    }
}
