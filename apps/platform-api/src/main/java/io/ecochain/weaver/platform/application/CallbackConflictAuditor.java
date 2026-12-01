package io.ecochain.weaver.platform.application;

import io.ecochain.weaver.platform.domain.repository.AuditRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Supplier;

/** Persists rejected Runtime callback evidence outside the rolled-back callback transaction. */
@Service
public class CallbackConflictAuditor {
    private final AuditRepository audits;
    private final Clock clock;
    private final Supplier<UUID> ids;

    public CallbackConflictAuditor(AuditRepository audits, Clock clock, Supplier<UUID> ids) {
        this.audits = audits;
        this.clock = clock;
        this.ids = ids;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void record(String actor, UUID runId) {
        Instant now = Instant.now(clock);
        audits.append(ids.get(), actor, "runtime.callback-conflict", "run", runId.toString(), "{}", now);
    }
}
