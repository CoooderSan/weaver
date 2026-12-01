package io.ecochain.weaver.platform.interfaces.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.application.ControlPlaneService;
import io.ecochain.weaver.platform.application.pool.RuntimeHostAdmissionReceiptService;
import io.ecochain.weaver.platform.application.pool.RuntimeHostLineageService;
import io.ecochain.weaver.platform.domain.model.RunEvent;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Collections;
import java.util.UUID;

import static io.ecochain.weaver.platform.interfaces.http.ApiDtos.*;

/**
 * Runtime → 平台回调面：heartbeat / lineage / 准入回执投影 / events / result
 */
@RestController
@RequestMapping("/internal/v1")
public class RuntimeCallbackController {
    private final ControlPlaneService service;
    private final ObjectMapper json;
    private final RuntimeCallbackRequestReader callbackRequests;
    private final RuntimeHostLineageService hostLineages;
    private final RuntimeHostAdmissionReceiptService admissionReceipts;

    /**
     * @param service 控制面；不可空
     * @param json JSON；不可空
     * @param callbackRequests 回调读入；不可空
     * @param hostLineages lineage 投影；不可空
     * @param admissionReceipts 准入回执投影；不可空
     */
    public RuntimeCallbackController(ControlPlaneService service, ObjectMapper json,
                                     RuntimeCallbackRequestReader callbackRequests,
                                     RuntimeHostLineageService hostLineages,
                                     RuntimeHostAdmissionReceiptService admissionReceipts) {
        this.service = service;
        this.json = json;
        this.callbackRequests = callbackRequests;
        this.hostLineages = hostLineages;
        this.admissionReceipts = admissionReceipts;
    }

    @GetMapping("/runtimes/{runtimeId}/host-lineage")
    public ResponseEntity<HostLineageResponse> getHostLineage(@PathVariable UUID runtimeId) {
        return hostLineages.find(runtimeId)
                .map(id -> ResponseEntity.ok(new HostLineageResponse(id)))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @PostMapping("/runtimes/{runtimeId}/host-lineage")
    public ResponseEntity<HostLineageResponse> registerHostLineage(@PathVariable UUID runtimeId,
                                                                   @Valid @RequestBody HostLineageRequest request) {
        UUID canonical = hostLineages.registerOrResolve(runtimeId, request.hostStateLineageId());
        return ResponseEntity.ok(new HostLineageResponse(canonical));
    }

    @GetMapping("/runtimes/{runtimeId}/admission-receipts/{revisionId}")
    public ResponseEntity<HostAdmissionReceiptResponse> getAdmissionReceipt(
            @PathVariable UUID runtimeId, @PathVariable UUID revisionId) {
        return admissionReceipts.find(runtimeId, revisionId)
                .map(canonical -> ResponseEntity.ok(new HostAdmissionReceiptResponse(canonical)))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @PostMapping("/runtimes/{runtimeId}/admission-receipts/{revisionId}")
    public ResponseEntity<HostAdmissionReceiptResponse> registerAdmissionReceipt(
            @PathVariable UUID runtimeId, @PathVariable UUID revisionId,
            @Valid @RequestBody HostAdmissionReceiptRequest request) {
        String canonical = admissionReceipts.registerOrResolve(
                runtimeId, revisionId, request.receiptCanonical(), request.admittedAt());
        return ResponseEntity.ok(new HostAdmissionReceiptResponse(canonical));
    }

    @PostMapping("/runtimes/{runtimeId}/heartbeat")
    @Transactional
    public ResponseEntity<Void> heartbeat(@PathVariable UUID runtimeId,
                                          @Valid @RequestBody RuntimeHeartbeat request) {
        service.heartbeat(runtimeId, request.adapterVersion(), request.health(), request.capabilities(),
                request.observedAt());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/runs/{runId}/events")
    public ResponseEntity<Void> appendEvents(@PathVariable UUID runId,
                                             HttpServletRequest http) {
        var callback = callbackRequests.events(http);
        RunEventBatch request = callback.value();
        String key = idempotencyKey(http);
        service.appendEvents(runId, request.events().stream().map(event -> new RunEvent(
                event.runId(), event.sessionId(), event.cursor(), event.type(), event.occurredAt(),
                stringify(event.payload()))).toList(), key, requestHash(key, callback.document()));
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/runs/{runId}/result")
    public ResponseEntity<Void> completeRun(@PathVariable UUID runId,
                                            HttpServletRequest http) {
        var callback = callbackRequests.result(http);
        RunResult request = callback.value();
        if (!runId.equals(request.runId())) {
            throw new IllegalArgumentException("callback path runId does not match request runId");
        }
        String key = idempotencyKey(http);
        service.completeRun(runId, request.sessionId(), request.outcome(), json.valueToTree(request),
                request.completedAt(), key, requestHash(key, callback.document()));
        return ResponseEntity.noContent().build();
    }

    private String idempotencyKey(HttpServletRequest request) {
        var values = Collections.list(request.getHeaders("Idempotency-Key"));
        if (values.isEmpty()) return null;
        if (values.size() != 1 || values.getFirst() == null || values.getFirst().isBlank()
                || values.getFirst().length() > 255) {
            throw new IllegalArgumentException("invalid Idempotency-Key");
        }
        return values.getFirst();
    }

    private String requestHash(String key, com.fasterxml.jackson.databind.JsonNode request) {
        return key == null ? null : RuntimeCallbackRequestDigest.digest(json, request);
    }

    private String stringify(Object value) {
        try { return json.writeValueAsString(value); }
        catch (Exception failure) { throw new IllegalArgumentException("invalid JSON", failure); }
    }
}
