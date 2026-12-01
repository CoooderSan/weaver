package io.ecochain.weaver.platform.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.ecochain.weaver.platform.application.remotemcp.RemoteMcpMountService;
import io.ecochain.weaver.platform.application.security.Authorizer;
import io.ecochain.weaver.platform.domain.repository.PlatformReadRepository;
import io.ecochain.weaver.platform.domain.repository.PlatformRepository;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PlatformReadServiceTest {
    @Test
    void deniedAuthorizationPrecedesEveryRepositoryRead() {
        var reads = mock(PlatformReadRepository.class);
        var platform = mock(PlatformRepository.class);
        var remoteMcp = mock(RemoteMcpMountService.class);
        Authorizer denied = (action, type, id) -> { throw new AccessDeniedException("denied"); };
        var service = new PlatformReadService(reads,platform,denied,new ObjectMapper(),remoteMcp);
        UUID id = UUID.randomUUID();
        assertThatThrownBy(() -> service.listRuns(Map.of())).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> service.getLineage(id)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> service.getAgent(id)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> service.getRuntime(id)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> service.getDeployment(id)).isInstanceOf(AccessDeniedException.class);
        verifyNoInteractions(reads,platform,remoteMcp);
    }

    @Test
    void safeConfigurationRequiresBoundedIntegerValuesAndReportsOmissions() {
        var reads = mock(PlatformReadRepository.class);
        var remoteMcp = mock(RemoteMcpMountService.class);
        when(remoteMcp.projectForRevision(any())).thenReturn(JsonNodeFactory.instance.arrayNode());
        var service = new PlatformReadService(reads,mock(PlatformRepository.class),(a,t,i) -> {},new ObjectMapper(),remoteMcp);
        UUID id = UUID.randomUUID();
        for (String raw : new String[]{
                "{\"timeoutMs\":0,\"maxOutputTokens\":1000001}",
                "{\"timeoutMs\":3600001,\"maxOutputTokens\":-1}",
                "{\"timeoutMs\":\"secret\",\"maxOutputTokens\":1.5}",
                "{\"timeoutMs\":9223372036854775808,\"maxOutputTokens\":null}",
                "{\"secret\":{\"apiKey\":\"secret\"}}"
        }) {
            when(reads.findDeployment(id)).thenReturn(Optional.of(row(id,raw)));
            assertThat(service.getDeployment(id).configuration()).isEmpty();
            assertThat(service.getDeployment(id).configurationRedacted()).isTrue();
        }
        when(reads.findDeployment(id)).thenReturn(Optional.of(row(id,"{\"timeoutMs\":60000,\"maxOutputTokens\":256}")));
        assertThat(service.getDeployment(id).configuration()).containsExactlyInAnyOrderEntriesOf(Map.of("timeoutMs",60000,"maxOutputTokens",256));
        assertThat(service.getDeployment(id).configurationRedacted()).isFalse();
        assertThat(service.getDeployment(id).mcpServers()).isEmpty();
    }

    private static PlatformReadRepository.DeploymentRow row(UUID id, String config) {
        return new PlatformReadRepository.DeploymentRow(id,"deployment",id,Instant.EPOCH,id,"agent",id,"v1",id,"runtime",1,config,"legacy");
    }
}
