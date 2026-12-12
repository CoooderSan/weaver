package io.ecochain.weaver.platform.infrastructure.security;

import io.ecochain.weaver.platform.application.security.Authorizer;
import io.ecochain.weaver.platform.application.security.IdentityProvider;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;

@Component
public class RoleAuthorizer implements Authorizer {
    private final IdentityProvider identities;

    public RoleAuthorizer(IdentityProvider identities) { this.identities = identities; }

    /**
     * 管理主体可做全部已建模动作；调用方凭证只允许创建/读取自己的 Run
     *
     * @param action       动作；不可空
     * @param resourceType 资源类型；不可空
     * @param resourceId   资源 ID；不可空
     */
    @Override
    public void require(String action, String resourceType, String resourceId) {
        var identity = identities.currentIdentity();
        if (identity.roles().contains("ROLE_PLATFORM_USER")) {
            return;
        }
        // 外部调用方不得升级为管理主体，只能 create/read run
        if (identity.roles().contains("ROLE_INVOKER") && "run".equals(resourceType)
                && ("create".equals(action) || "read".equals(action))) {
            return;
        }
        throw new AccessDeniedException("identity cannot " + action + " " + resourceType);
    }
}
