package io.ecochain.weaver.platform.infrastructure.persistence.repository;

import io.ecochain.weaver.platform.application.invocation.InvocationKeyBindings;
import io.ecochain.weaver.platform.infrastructure.persistence.mapper.DeploymentInvocationKeyMapper;
import org.springframework.stereotype.Repository;
import java.time.Instant;
import java.util.UUID;

@Repository
public class MyBatisInvocationKeyBindings implements InvocationKeyBindings {
    private final DeploymentInvocationKeyMapper mapper;
    public MyBatisInvocationKeyBindings(DeploymentInvocationKeyMapper mapper) { this.mapper = mapper; }
    @Override public String findKey(UUID id) { return mapper.findKey(id); }
    @Override public UUID findDeployment(String key) { return mapper.findDeployment(key); }
    @Override public boolean insert(UUID id, String key, Instant now) {
        int count = mapper.insert(id, key, now);
        if (count != 0 && count != 1) throw new IllegalStateException("Unexpected binding insert count");
        return count == 1;
    }
}
