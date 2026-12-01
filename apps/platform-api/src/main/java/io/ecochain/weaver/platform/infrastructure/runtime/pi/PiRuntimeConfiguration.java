package io.ecochain.weaver.platform.infrastructure.runtime.pi;

import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryProvider;
import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryStatePort;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Opt-in control-plane wiring for an admitted Pi runtime host.
 *
 * <p>The host integration owns the immutable {@link PiRuntimeExecutionPort.Registration}
 * bean. Enabling this configuration without that registration fails application startup,
 * so a property alone can never make Pi routable. The registration contains only the
 * provider-neutral admission and execution ports; the Pi SDK remains isolated in the
 * separately reviewed host.</p>
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "weaver.platform.pi.enabled", havingValue = "true")
public class PiRuntimeConfiguration {
    @Bean
    PiRuntimeExecutionPort piRuntimeExecutionPort(PiRuntimeExecutionPort.Registration registration) {
        return new PiRuntimeExecutionPort(registration);
    }

    @Bean
    PiRuntimeRecoveryProjection piRuntimeRecoveryProjection(RuntimeRecoveryStatePort state,
                                                             PiRuntimeRecoveryMutation mutation) {
        return new PiRuntimeRecoveryProjection(state, mutation);
    }

    @Bean
    RuntimeRecoveryProvider piRuntimeRecoveryProvider(PiRuntimeRecoveryRegistration registration,
                                                      PiRuntimeRecoveryProjection projection) {
        return new RuntimeRecoveryProvider("pi", registration.requireHostOwnedRecovery(), projection);
    }
}
