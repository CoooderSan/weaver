package io.ecochain.weaver.platform.domain.model;

import io.ecochain.weaver.platform.domain.model.RuntimeReadiness.Outcome;
import io.ecochain.weaver.platform.domain.model.RuntimeReadiness.Phase;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

/** Canonical, provider-neutral digests for durable readiness evidence. */
public final class RuntimeReadinessDigests {
    public static final String CHALLENGE_SCHEMA = "weaver.runtime-readiness-challenge.v1";
    public static final String RECEIPT_SCHEMA = "weaver.runtime-readiness-receipt.v1";

    private RuntimeReadinessDigests() {}

    public static String challenge(UUID id, UUID runtimeId, UUID jobId, Phase phase,
                                   String runtimeInstanceId, String runtimeReleaseDigest,
                                   String compositionSetDigest, String bindingSetDigest,
                                   UUID incarnationId, String configDigest, long fencingToken,
                                   Instant challengedAt) {
        return sha256(String.join("\n", CHALLENGE_SCHEMA, id.toString(), runtimeId.toString(),
                jobId.toString(), phase.name(), runtimeReleaseDigest, runtimeInstanceId,
                compositionSetDigest, bindingSetDigest, incarnationId.toString(), configDigest,
                Long.toString(fencingToken), challengedAt.toString()));
    }

    public static String receipt(String challengeDigest, Outcome outcome, String reasonCode,
                                 String evidenceDigest) {
        return sha256(String.join("\n", RECEIPT_SCHEMA, challengeDigest, outcome.name(),
                reasonCode, evidenceDigest));
    }

    public static String sha256(String value) {
        try {
            return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
