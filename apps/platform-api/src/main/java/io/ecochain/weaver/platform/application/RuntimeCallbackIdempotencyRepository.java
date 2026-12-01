package io.ecochain.weaver.platform.application;

import java.util.UUID;

/** Durable operation identity for optional Runtime callback retries. */
public interface RuntimeCallbackIdempotencyRepository {
    Claim claim(UUID runId, String operation, String key, String requestHash);

    enum Claim { NEW, REPLAY, CONFLICT }
}
