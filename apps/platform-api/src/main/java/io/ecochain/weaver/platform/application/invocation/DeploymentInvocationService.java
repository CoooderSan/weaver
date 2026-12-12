package io.ecochain.weaver.platform.application.invocation;

import io.ecochain.weaver.platform.application.ResourceNotFoundException;
import io.ecochain.weaver.platform.application.security.Authorizer;
import io.ecochain.weaver.platform.application.security.IdentityProvider;
import io.ecochain.weaver.platform.domain.repository.AuditRepository;
import io.ecochain.weaver.platform.domain.repository.PlatformReadRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Supplier;

@Service
public class DeploymentInvocationService {
    public record Binding(UUID deploymentId, String invocationKey) {}
    public record Bound(Binding binding, boolean created) {}

    private final InvocationKeyBindings bindings;
    private final PlatformReadRepository platform;
    private final Authorizer authorizer;
    private final IdentityProvider identities;
    private final AuditRepository audits;
    private final Clock clock;
    private final Supplier<UUID> ids;

    public DeploymentInvocationService(InvocationKeyBindings bindings, PlatformReadRepository platform,
            Authorizer authorizer, IdentityProvider identities, AuditRepository audits, Clock clock, Supplier<UUID> ids) {
        this.bindings = bindings;
        this.platform = platform;
        this.authorizer = authorizer;
        this.identities = identities;
        this.audits = audits;
        this.clock = clock;
        this.ids = ids;
    }

    public Binding read(UUID deploymentId) {
        authorizer.require("read", "deployment", deploymentId.toString());
        requireDeployment(deploymentId);
        return new Binding(deploymentId, bindings.findKey(deploymentId));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Bound bind(UUID deploymentId, String key) {
        authorizer.require("update", "deployment", deploymentId.toString());
        InvocationKey.requireValid(key);
        requireDeployment(deploymentId);
        Instant now = Instant.now(clock);
        boolean created = bindings.insert(deploymentId, key, now);
        // INSERT ON CONFLICT waits for competing commit; bypass MyBatis cached absence.
        String actual = bindings.findKey(deploymentId);
        if (!key.equals(actual)) throw new InvocationKeyConflictException();
        if (created) {
            audits.append(ids.get(), identities.currentIdentity().subject(), "deployment.invocation-key-bound",
                    "deployment", deploymentId.toString(), "{}", now);
        }
        return new Bound(new Binding(deploymentId, actual), created);
    }

    /**
     * 管理入口按 invocation key 解析 Deployment，要求 PLATFORM_USER 可创建 Run
     *
     * @param key invocation key；不可空，须符合既有格式
     * @return 绑定的 Deployment ID
     */
    public UUID resolveForRun(String key) {
        authorizer.require("create", "run", "new");
        return resolveDeployment(key);
    }

    /**
     * 只按地址解析 Deployment，不做主体鉴权
     *
     * <p>原因：外部调用缺凭证必须先落到 401 链；若在解析 key 时要求 create run，
     * 匿名请求会在评估凭证前变成 403，拒绝链写不进去。</p>
     *
     * @param key invocation key；不可空，须符合既有格式
     * @return 绑定的 Deployment ID
     */
    public UUID resolveDeployment(String key) {
        InvocationKey.requireValid(key);
        UUID deploymentId = bindings.findDeployment(key);
        if (deploymentId == null) throw new ResourceNotFoundException("deployment invocation key");
        return deploymentId;
    }

    private void requireDeployment(UUID id) {
        platform.findDeployment(id).orElseThrow(() -> new ResourceNotFoundException("deployment"));
    }
}
