package io.ecochain.weaver.platform.application.pool;

import io.ecochain.weaver.platform.domain.repository.RuntimeHostLineageRepository;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * host lineage 平台权威解析单测
 */
class RuntimeHostLineageServiceTest {
    private static final Instant NOW = Instant.parse("2026-10-31T06:00:00Z");
    private static final UUID RUNTIME = UUID.fromString("ffffffff-6666-4666-8666-666666666666");
    private static final UUID PROPOSED = UUID.fromString("99999999-7777-4777-8777-777777777777");
    private static final UUID CANONICAL = UUID.fromString("88888888-8888-4888-8888-888888888888");

    @Test
    void findAndRegisterOrResolveDelegateToRepository() {
        RuntimeHostLineageRepository lineages = mock(RuntimeHostLineageRepository.class);
        RuntimeHostLineageService service = new RuntimeHostLineageService(
                lineages, Clock.fixed(NOW, ZoneOffset.UTC));
        when(lineages.find(RUNTIME)).thenReturn(Optional.of(CANONICAL));
        when(lineages.upsertCanonical(RUNTIME, PROPOSED, NOW)).thenReturn(CANONICAL);

        assertThat(service.find(RUNTIME)).contains(CANONICAL);
        assertThat(service.registerOrResolve(RUNTIME, PROPOSED)).isEqualTo(CANONICAL);
        verify(lineages).upsertCanonical(RUNTIME, PROPOSED, NOW);
    }
}
