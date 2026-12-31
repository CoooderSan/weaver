package io.ecochain.weaver.platform.infrastructure.runtime;

import io.ecochain.weaver.platform.infrastructure.runtime.pi.PiAgentHostGateway;
import io.ecochain.weaver.platform.infrastructure.runtime.pi.PiManagedRuntimeAuthority;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class DshProbeProviderTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
            .withBean(PiAgentHostGateway.class, () -> mock(PiAgentHostGateway.class))
            .withBean(PiManagedRuntimeAuthority.class, () -> mock(PiManagedRuntimeAuthority.class))
            .withUserConfiguration(DshProbeProvider.class);

    @Test
    void requiresLocalAndExplicitOptIn() {
        var local = context.withPropertyValues("spring.profiles.active=local");
        String enabled = "weaver.platform.dsh-probe.enabled=true";
        context.withPropertyValues(enabled).run(c -> assertThat(c).doesNotHaveBean(DshProbeProvider.class));
        local.run(c -> assertThat(c).doesNotHaveBean(DshProbeProvider.class));
        local.withPropertyValues(enabled).run(c -> assertThat(c).hasSingleBean(DshProbeProvider.class));
    }
}
