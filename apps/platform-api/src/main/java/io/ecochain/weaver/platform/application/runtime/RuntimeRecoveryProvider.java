package io.ecochain.weaver.platform.application.runtime;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Explicitly pairs one provider's durable recovery source with its trusted projection.
 *
 * <p>The key is control-plane metadata only. Provider-specific journal phases, execution
 * identities and replay rules remain behind the paired adapters.</p>
 */
public record RuntimeRecoveryProvider(
        String key,
        RuntimeRecoveryPort recovery,
        RuntimeRecoveryProjection projection) {
    private static final Pattern KEY = Pattern.compile("[a-z][a-z0-9-]{0,63}");

    public RuntimeRecoveryProvider {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(recovery, "recovery");
        Objects.requireNonNull(projection, "projection");
        if (!KEY.matcher(key).matches()) {
            throw new IllegalArgumentException("invalid-runtime-recovery-provider-key");
        }
    }
}
