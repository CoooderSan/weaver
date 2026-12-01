package io.ecochain.weaver.platform.application.pool;

import io.ecochain.weaver.platform.domain.repository.RuntimeHostAdmissionReceiptRepository;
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
 * 准入回执平台权威解析单测
 */
class RuntimeHostAdmissionReceiptServiceTest {
    private static final Instant NOW = Instant.parse("2026-11-03T02:00:00Z");
    private static final Instant ADMITTED = Instant.parse("2026-11-03T01:59:00Z");
    private static final UUID RUNTIME = UUID.fromString("cccccccc-3333-4333-8333-cccccccccccc");
    private static final UUID REVISION = UUID.fromString("dddddddd-4444-4444-8444-dddddddddddd");
    private static final String RECEIPT = "{\"admittedAt\":\"2026-11-03T01:59:00Z\"}";

    @Test
    void findAndRegisterOrResolveDelegateToRepository() {
        RuntimeHostAdmissionReceiptRepository receipts = mock(RuntimeHostAdmissionReceiptRepository.class);
        RuntimeHostAdmissionReceiptService service = new RuntimeHostAdmissionReceiptService(
                receipts, Clock.fixed(NOW, ZoneOffset.UTC));
        when(receipts.find(RUNTIME, REVISION)).thenReturn(Optional.of(RECEIPT));
        when(receipts.upsertCanonical(RUNTIME, REVISION, RECEIPT, ADMITTED, NOW)).thenReturn(RECEIPT);

        assertThat(service.find(RUNTIME, REVISION)).contains(RECEIPT);
        assertThat(service.registerOrResolve(RUNTIME, REVISION, RECEIPT, ADMITTED)).isEqualTo(RECEIPT);
        verify(receipts).upsertCanonical(RUNTIME, REVISION, RECEIPT, ADMITTED, NOW);
    }
}
