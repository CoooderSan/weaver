package io.ecochain.weaver.platform.infrastructure;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.util.UUID;
import java.util.function.Supplier;

@Configuration
public class PlatformCoreConfiguration {
    @Bean
    Clock platformClock() {
        return Clock.systemUTC();
    }

    @Bean
    Supplier<UUID> platformIds() {
        return UUID::randomUUID;
    }
}
