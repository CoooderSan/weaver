package io.ecochain.weaver.platform.application.pool;

import io.ecochain.weaver.platform.application.runtime.RuntimeBindingAuthority;
import io.ecochain.weaver.platform.application.runtime.RuntimeExecutionRequest;
import io.ecochain.weaver.platform.domain.model.ConversationReclaimState;
import io.ecochain.weaver.platform.domain.repository.ConversationPoolStateRepository;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConversationStickyServiceTest {
    private static final Instant NOW = Instant.parse("2026-10-31T01:00:00Z");

    @Test
    void applyStickyRewritesEndpointWhenPinned() {
        ConversationPoolStateRepository states = mock(ConversationPoolStateRepository.class);
        ConversationStickyService sticky = new ConversationStickyService(states, Clock.fixed(NOW, ZoneOffset.UTC));
        UUID conversationId = UUID.randomUUID();
        when(states.getOrDefault(conversationId)).thenReturn(new ConversationPoolStateRepository.Snapshot(
                conversationId, ConversationReclaimState.HOT, "replica-a", "http://10.0.0.8:8092", NOW, null, NOW));

        RuntimeExecutionRequest rewritten = sticky.applySticky(request(conversationId, "http://pi-durable-host:8092"));

        assertThat(rewritten.runtimeEndpoint()).isEqualTo("http://10.0.0.8:8092");
    }

    @Test
    void clearForRebindDropsStickySoNextTurnMayRepin() {
        ConversationPoolStateRepository states = mock(ConversationPoolStateRepository.class);
        ConversationStickyService sticky = new ConversationStickyService(states, Clock.fixed(NOW, ZoneOffset.UTC));
        UUID conversationId = UUID.randomUUID();

        sticky.clearForRebind(conversationId);

        verify(states).clearSticky(conversationId, NOW);
    }

    @Test
    void applyStickyKeepsOriginalWhenMissingOrSameEndpoint() {
        ConversationPoolStateRepository states = mock(ConversationPoolStateRepository.class);
        ConversationStickyService sticky = new ConversationStickyService(states, Clock.fixed(NOW, ZoneOffset.UTC));
        UUID conversationId = UUID.randomUUID();
        when(states.getOrDefault(conversationId)).thenReturn(new ConversationPoolStateRepository.Snapshot(
                conversationId, ConversationReclaimState.HOT, null, null, null, null, NOW));

        RuntimeExecutionRequest withoutConversation = request(null, "http://svc");
        assertThat(sticky.applySticky(withoutConversation)).isSameAs(withoutConversation);

        RuntimeExecutionRequest original = request(conversationId, "http://svc");
        assertThat(sticky.applySticky(original).runtimeEndpoint()).isEqualTo("http://svc");
    }

    @Test
    void pinAfterAcceptUsesFallbackAndIgnoresEmptyIdentity() {
        ConversationPoolStateRepository states = mock(ConversationPoolStateRepository.class);
        ConversationStickyService sticky = new ConversationStickyService(states, Clock.fixed(NOW, ZoneOffset.UTC));
        UUID conversationId = UUID.randomUUID();

        sticky.pinAfterAccept(null, "r1", "http://a", "http://fallback");
        sticky.pinAfterAccept(conversationId, null, null, null);
        sticky.pinAfterAccept(conversationId, "r1", " ", "http://fallback");

        verify(states).pinSticky(conversationId, "r1", "http://fallback", NOW);
    }

    private static RuntimeExecutionRequest request(UUID conversationId, String endpoint) {
        return new RuntimeExecutionRequest(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "{}", endpoint, "oci://x", "sha256:" + "a".repeat(64), "{}", "{}",
                0, 1, null, RuntimeBindingAuthority.DURABLE_EXECUTION_PORT, null, conversationId, null);
    }
}
