package io.ecochain.weaver.platform.application.admission;

import com.fasterxml.jackson.databind.JsonNode;
import io.ecochain.weaver.platform.application.publication.*;
import io.ecochain.weaver.platform.domain.repository.ReleaseReadinessRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.*;
import java.util.UUID;

/** One lease per bounded management exchange; never owns Run execution or its outbox. */
@Component
public class DeploymentAdmissionWorker {
    public enum Outcome { IDLE, OBSERVED, STALE }
    private final DeploymentAdmissions admissions;
    private final AgentHostGateway hosts;
    private final ManagedRuntimeAuthority authority;
    private final ReleaseReadinessRepository releases;
    private final java.time.Clock clock;
    private final boolean enabled;
    private final UUID owner=UUID.randomUUID();
    public DeploymentAdmissionWorker(DeploymentAdmissions admissions,AgentHostGateway hosts,ManagedRuntimeAuthority authority,
            ReleaseReadinessRepository releases, java.time.Clock clock,
            @Value("${weaver.platform.admission.worker-enabled:false}") boolean enabled) {
        this.admissions=admissions; this.hosts=hosts; this.authority=authority;
        this.releases=releases; this.clock=clock; this.enabled=enabled;
    }
    @Scheduled(fixedDelayString="${weaver.platform.admission.fixed-delay:1000}")
    public void scheduled() { if(enabled) tick(); }
    @Transactional(propagation=Propagation.NEVER)
    public Outcome tick() {
        if(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Admission network exchanges cannot join a transaction");
        var candidate=admissions.claim(owner,90);
        if(candidate.isEmpty()) return Outcome.IDLE;
        var work=candidate.get();
        if(work.attempts()>5) return outcome(admissions.failed(work,"UNKNOWN","attempts-exhausted",null));
        try {
            var binding=authority.authority(work.runtimeId());
            if(!binding.endpoint().toString().equals(work.endpoint())) throw new AgentAdmissionException(AgentAdmissionException.Kind.NOT_APPROVED,false);
            JsonNode bundle=AgentAdmissionProtocol.bundle(work.canonical(),work.runtimeId(),binding.lineageId(),binding.codeDigests());
            JsonNode receipt;
            try { receipt=hosts.get(work.runtimeId(),work.canonical()); }
            catch(AgentAdmissionException absent) {
                if(absent.kind()!=AgentAdmissionException.Kind.MISSING) throw absent;
                receipt=hosts.put(work.runtimeId(),work.canonical()).receipt();
            }
            AgentAdmissionProtocol.receipt(receipt,bundle);
            boolean admitted=admissions.ready(work,receipt);
            if (admitted) recordReleaseReadiness(bundle,receipt);
            return outcome(admitted);
        } catch(AgentAdmissionException failure) {
            return outcome(switch(failure.kind()) {
                case NOT_APPROVED -> admissions.failed(work,"REJECTED","host-not-approved",null);
                case CONFLICT -> admissions.failed(work,"REJECTED","host-conflict",null);
                case REJECTED,INVALID_REQUEST -> admissions.failed(work,"REJECTED","host-rejected",null);
                case INVALID_RESPONSE -> admissions.failed(work,"UNKNOWN","host-invalid-response",null);
                default -> admissions.failed(work,"UNKNOWN","host-unavailable",work.attempts()>=5?null:Math.min(300,1<<work.attempts()));
            });
        } catch(DeploymentAdmissionException failure) {
            if (failure.kind() == DeploymentAdmissionException.Kind.HOST_NOT_APPROVED)
                return outcome(admissions.failed(work, "REJECTED", "host-not-approved", null));
            if (failure.kind() == DeploymentAdmissionException.Kind.HOST_UNAVAILABLE)
                return outcome(admissions.failed(work, "UNKNOWN", "host-unavailable", work.attempts() >= 5 ? null : 1 << work.attempts()));
            return outcome(admissions.failed(work,"UNKNOWN","state-integrity",null));
        } catch(IllegalArgumentException failure) {
            return outcome(admissions.failed(work,"UNKNOWN","state-integrity",null));
        }
    }
    /**
     * Anchors READY to the immutable release tuple so a replacement pod
     * inherits it. A bookkeeping failure must never fail an admitted deployment.
     */
    private void recordReleaseReadiness(JsonNode bundle,JsonNode receipt) {
        try {
            ReleaseReadinessIdentities.fromBundle(bundle).ifPresent(identity ->
                    releases.markReady(identity,
                            AgentAdmissionProtocol.digest(receipt.path("requestDigest").asText()),
                            clock.instant()));
        } catch(RuntimeException ignored) {
            // Readiness recording is additive; the admission receipt remains authoritative.
        }
    }

    private static Outcome outcome(boolean updated) { return updated?Outcome.OBSERVED:Outcome.STALE; }
}
