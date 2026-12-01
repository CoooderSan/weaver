package io.ecochain.weaver.platform.infrastructure.runtime.pi;

import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionPort;
import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryPort;
import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryProvider;
import io.ecochain.weaver.platform.application.runtime.RuntimeRecoveryStatePort;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PiRuntimeConfigurationTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(PiRuntimeConfiguration.class);

    @Test
    void staysAbsentByDefaultEvenWhenAHostRegistrationExists() {
        context.withUserConfiguration(AdmittedHost.class).run(candidate ->
                assertThat(candidate).doesNotHaveBean(PiRuntimeExecutionPort.class));
    }

    @Test
    void failsClosedWhenEnabledWithoutAHostOwnedRegistration() {
        context.withPropertyValues("weaver.platform.pi.enabled=true").run(candidate -> {
            assertThat(candidate).hasFailed();
            assertThat(candidate.getStartupFailure()).hasRootCauseInstanceOf(
                    org.springframework.beans.factory.NoSuchBeanDefinitionException.class);
        });
    }

    @Test
    void rejectsAnArbitraryRecoveryRegistrationEvenWithAnAdmittedExecutionHost() {
        context.withPropertyValues("weaver.platform.pi.enabled=true")
                .withUserConfiguration(ExecutionOnlyHost.class, RecoverySupport.class,
                        ArbitraryRecoveryRegistration.class)
                .run(candidate -> {
                    assertThat(candidate).hasFailed();
                    assertThat(candidate.getStartupFailure()).hasRootCauseInstanceOf(IllegalArgumentException.class);
                    assertThat(candidate.getStartupFailure()).hasRootCauseMessage(
                            "pi recovery registration must be created by the host-owned factory");
                });
    }

    @Test
    void rejectsAnArbitraryRegistrationBeanEvenWhenThePropertyIsEnabled() {
        context.withPropertyValues("weaver.platform.pi.enabled=true")
                .withUserConfiguration(ArbitraryRegistration.class)
                .run(candidate -> {
                    assertThat(candidate).hasFailed();
                    assertThat(candidate.getStartupFailure()).hasRootCauseInstanceOf(IllegalArgumentException.class);
                    assertThat(candidate.getStartupFailure()).hasRootCauseMessage(
                            "pi runtime registration must be created by the host-owned factory");
                });
    }

    @Test
    void contributesTheProviderNeutralPortOnlyForAnEnabledRegisteredHost() {
        context.withPropertyValues("weaver.platform.pi.enabled=true")
                .withUserConfiguration(AdmittedHost.class)
                .run(candidate -> {
                    assertThat(candidate).hasNotFailed();
                    assertThat(candidate).hasSingleBean(PiRuntimeExecutionPort.class);
                    assertThat(candidate.getBeansOfType(RuntimeExecutionPort.class))
                            .containsOnlyKeys("piRuntimeExecutionPort");
                    assertThat(candidate.getBean(PiRuntimeExecutionPort.class).claimsRuntime(AdmittedHost.RUNTIME_ID))
                            .isTrue();
                    assertThat(candidate).hasSingleBean(RuntimeRecoveryProvider.class);
                    assertThat(candidate.getBean(RuntimeRecoveryProvider.class).key()).isEqualTo("pi");
                });
    }

    @Configuration(proxyBeanMethods = false)
    static class AdmittedHost {
        static final UUID RUNTIME_ID = UUID.fromString("00000000-0000-0000-0000-0000000000a1");

        @Bean
        PiRuntimeExecutionPort.Registration piRuntimeRegistration() {
            PiRuntimeExecutionPort.Provider provider = mock(PiRuntimeExecutionPort.Provider.class);
            when(provider.ready()).thenReturn(true);
            return PiRuntimeExecutionPort.hostOwnedRegistration(RUNTIME_ID::equals, provider);
        }

        @Bean
        PiRuntimeRecoveryRegistration piRuntimeRecoveryRegistration() {
            PiRuntimeRecoveryTransport transport = mock(PiRuntimeRecoveryTransport.class);
            return PiRuntimeRecoveryRegistration.hostOwned(RUNTIME_ID, transport);
        }

        @Bean
        RuntimeRecoveryStatePort runtimeRecoveryStatePort() {
            return mock(RuntimeRecoveryStatePort.class);
        }

        @Bean
        PiRuntimeRecoveryMutation piRuntimeRecoveryMutation() {
            return mock(PiRuntimeRecoveryMutation.class);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class ArbitraryRegistration {
        @Bean
        PiRuntimeExecutionPort.Registration piRuntimeRegistration() {
            PiRuntimeExecutionPort.Provider provider = mock(PiRuntimeExecutionPort.Provider.class);
            when(provider.ready()).thenReturn(true);
            return new PiRuntimeExecutionPort.Registration(id -> true, provider);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class ExecutionOnlyHost {
        @Bean
        PiRuntimeExecutionPort.Registration piRuntimeRegistration() {
            PiRuntimeExecutionPort.Provider provider = mock(PiRuntimeExecutionPort.Provider.class);
            when(provider.ready()).thenReturn(true);
            return PiRuntimeExecutionPort.hostOwnedRegistration(AdmittedHost.RUNTIME_ID::equals, provider);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class RecoverySupport {
        @Bean
        RuntimeRecoveryStatePort runtimeRecoveryStatePort() {
            return mock(RuntimeRecoveryStatePort.class);
        }

        @Bean
        PiRuntimeRecoveryMutation piRuntimeRecoveryMutation() {
            return mock(PiRuntimeRecoveryMutation.class);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class ArbitraryRecoveryRegistration {
        @Bean(name = "arbitraryPiRuntimeRecoveryRegistration")
        PiRuntimeRecoveryRegistration piRuntimeRecoveryRegistration() {
            return new PiRuntimeRecoveryRegistration(mock(RuntimeRecoveryPort.class));
        }
    }
}
