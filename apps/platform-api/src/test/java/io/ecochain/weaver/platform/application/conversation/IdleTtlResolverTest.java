package io.ecochain.weaver.platform.application.conversation;

import io.ecochain.weaver.platform.domain.model.ConversationReclaimState;
import io.ecochain.weaver.platform.domain.model.IdleTtlSource;
import io.ecochain.weaver.platform.domain.model.RuntimePoolState;
import io.ecochain.weaver.platform.domain.repository.ConversationPoolStateRepository;
import io.ecochain.weaver.platform.domain.repository.RuntimePoolWorkloadRepository;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * TC-01：idle TTL 优先级 invoke &gt; workload &gt; platform
 */
class IdleTtlResolverTest {
    private static final Instant NOW = Instant.parse("2026-10-31T04:00:00Z");
    private static final UUID CONVERSATION = UUID.fromString("aaaaaaaa-1111-4111-8111-111111111111");
    private static final UUID RUNTIME = UUID.fromString("bbbbbbbb-2222-4222-8222-222222222222");

    @Test
    void invokeOverrideWinsOverWorkload() {
        ConversationPoolStateRepository poolStates = mock(ConversationPoolStateRepository.class);
        RuntimePoolWorkloadRepository workloads = mock(RuntimePoolWorkloadRepository.class);
        when(poolStates.getOrDefault(CONVERSATION)).thenReturn(new ConversationPoolStateRepository.Snapshot(
                CONVERSATION, ConversationReclaimState.HOT, null, null, null, 90, NOW));
        when(workloads.findByRuntimeId(RUNTIME)).thenReturn(Optional.of(
                new RuntimePoolWorkloadRepository.Workload(
                        RUNTIME, "ns", "dep", "hpa", 2, RuntimePoolState.WARM, 1800, NOW)));

        IdleTtlResolver.Effective effective = IdleTtlResolver.resolve(CONVERSATION, RUNTIME, poolStates, workloads);

        assertThat(effective.seconds()).isEqualTo(90);
        assertThat(effective.source()).isEqualTo(IdleTtlSource.INVOKE);
    }

    @Test
    void workloadDefaultUsedWhenNoInvokeOverride() {
        ConversationPoolStateRepository poolStates = mock(ConversationPoolStateRepository.class);
        RuntimePoolWorkloadRepository workloads = mock(RuntimePoolWorkloadRepository.class);
        when(poolStates.getOrDefault(CONVERSATION)).thenReturn(new ConversationPoolStateRepository.Snapshot(
                CONVERSATION, ConversationReclaimState.HOT, null, null, null, null, NOW));
        when(workloads.findByRuntimeId(RUNTIME)).thenReturn(Optional.of(
                new RuntimePoolWorkloadRepository.Workload(
                        RUNTIME, "ns", "dep", "hpa", 2, RuntimePoolState.WARM, 900, NOW)));

        IdleTtlResolver.Effective effective = IdleTtlResolver.resolve(CONVERSATION, RUNTIME, poolStates, workloads);

        assertThat(effective.seconds()).isEqualTo(900);
        assertThat(effective.source()).isEqualTo(IdleTtlSource.WORKLOAD);
    }

    @Test
    void platformDefaultWhenWorkloadMissing() {
        ConversationPoolStateRepository poolStates = mock(ConversationPoolStateRepository.class);
        RuntimePoolWorkloadRepository workloads = mock(RuntimePoolWorkloadRepository.class);
        when(poolStates.getOrDefault(CONVERSATION)).thenReturn(new ConversationPoolStateRepository.Snapshot(
                CONVERSATION, ConversationReclaimState.HOT, null, null, null, null, NOW));
        when(workloads.findByRuntimeId(RUNTIME)).thenReturn(Optional.empty());

        IdleTtlResolver.Effective effective = IdleTtlResolver.resolve(CONVERSATION, RUNTIME, poolStates, workloads);

        assertThat(effective.seconds()).isEqualTo(IdleTtlResolver.PLATFORM_DEFAULT_SECONDS);
        assertThat(effective.source()).isEqualTo(IdleTtlSource.PLATFORM);
    }

    @Test
    void requireValidOverrideRejectsOutOfRange() {
        assertThat(IdleTtlResolver.requireValidOverride(60)).isEqualTo(60);
        assertThatThrownBy(() -> IdleTtlResolver.requireValidOverride(59))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> IdleTtlResolver.requireValidOverride(604_801))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
