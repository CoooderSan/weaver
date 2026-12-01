package io.ecochain.weaver.platform.domain.model;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Immutable identity of an admitted execution release.
 *
 * <p>This is the admission anchor for ephemeral runtimes: it does not contain a
 * host, pod, or incarnation, so a replacement process serving the same release
 * inherits readiness.</p>
 */
public record ReleaseReadinessIdentity(String runtimeReleaseDigest, String artifactDigest) {
    private static final Pattern DIGEST = Pattern.compile("sha256:[a-f0-9]{64}");

    public ReleaseReadinessIdentity {
        requireDigest(runtimeReleaseDigest, "runtimeReleaseDigest");
        requireDigest(artifactDigest, "artifactDigest");
    }

    /** Stable composite key used in logs and audit; not a wire contract. */
    public String canonical() {
        return runtimeReleaseDigest + "|" + artifactDigest;
    }

    private static void requireDigest(String value, String field) {
        Objects.requireNonNull(value, field);
        if (!DIGEST.matcher(value).matches()) {
            throw new IllegalArgumentException(field + " must be a sha256 digest");
        }
    }
}
