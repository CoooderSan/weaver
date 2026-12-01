package io.ecochain.weaver.platform.support;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.DockerClientFactory;

/**
 * Database for integration tests, with two modes.
 *
 * <p>Default: Testcontainers starts a throwaway Postgres, which needs a Docker
 * daemon. A gate container usually has none, so the same tests accept an external
 * database through {@code WEAVER_TEST_PG_URL} (plus {@code _USER} and {@code _PASSWORD}).
 * That is what lets the merge-request quality gate collect coverage for the JDBC
 * adapters instead of reporting them as untested code.</p>
 */
public final class PostgresTestSupport {
    private static PostgreSQLContainer<?> container;

    private PostgresTestSupport() {
    }

    /** True when an external database was supplied by the environment. */
    public static boolean external() {
        String url = System.getenv("WEAVER_TEST_PG_URL");
        return url != null && !url.isBlank();
    }

    /**
     * True when these tests can run: either an external database is configured, or a
     * Docker daemon is reachable so Testcontainers can start one.
     */
    public static boolean available() {
        return external() || DockerClientFactory.instance().isDockerAvailable();
    }

    /** Registers the datasource properties for whichever mode is active. */
    public static void register(DynamicPropertyRegistry registry) {
        if (external()) {
            registry.add("spring.datasource.url", () -> System.getenv("WEAVER_TEST_PG_URL"));
            registry.add("spring.datasource.username", () -> System.getenv("WEAVER_TEST_PG_USER"));
            registry.add("spring.datasource.password", () -> System.getenv("WEAVER_TEST_PG_PASSWORD"));
            return;
        }
        registry.add("spring.datasource.url", () -> started().getJdbcUrl());
        registry.add("spring.datasource.username", () -> started().getUsername());
        registry.add("spring.datasource.password", () -> started().getPassword());
    }

    private static synchronized PostgreSQLContainer<?> started() {
        // Assign only after the start succeeded: a container that failed to start must not be
        // returned later as if it were running, which hides the real failure behind
        // "Mapped port can only be obtained after the container is started".
        if (container == null) {
            PostgreSQLContainer<?> fresh = new PostgreSQLContainer<>("postgres:16-alpine")
                    ;
            fresh.start();
            container = fresh;
        }
        return container;
    }
}
