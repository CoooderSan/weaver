package io.ecochain.weaver.platform;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
@MapperScan("io.ecochain.weaver.platform.infrastructure.persistence.mapper")
@EnableScheduling
public class WeaverPlatformApplication {
    public static void main(String[] args) {
        SpringApplication.run(WeaverPlatformApplication.class, args);
    }
}
