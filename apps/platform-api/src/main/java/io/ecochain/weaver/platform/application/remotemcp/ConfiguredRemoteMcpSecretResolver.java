package io.ecochain.weaver.platform.application.remotemcp;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * MVP secretRef registry：从配置/环境枚举已知可解析引用名，不回显明文
 * <p>
 * 配置项 {@code weaver.remote-mcp.secret-refs} 为逗号分隔引用名；环境变量
 * {@code WEAVER_REMOTE_MCP_SECRET_REFS} 作为补充。值为存在性门禁，不是 secret 本体
 */
@Component
public class ConfiguredRemoteMcpSecretResolver implements RemoteMcpSecretResolver {
    private final Set<String> knownRefs;

    /**
     * Spring 注入构造器：存在多构造器时必须显式 @Autowired
     *
     * @param configured 逗号分隔的已知 secretRef；可空
     */
    @Autowired
    public ConfiguredRemoteMcpSecretResolver(@Value("${weaver.remote-mcp.secret-refs:}") String configured) {
        Set<String> refs = new LinkedHashSet<>();
        refs.addAll(parse(configured));
        refs.addAll(parse(System.getenv("WEAVER_REMOTE_MCP_SECRET_REFS")));
        this.knownRefs = Set.copyOf(refs);
    }

    /**
     * 测试与显式注入用
     *
     * @param knownRefs 已知可解析引用集合；不可为 null
     */
    public ConfiguredRemoteMcpSecretResolver(Set<String> knownRefs) {
        this.knownRefs = Set.copyOf(Objects.requireNonNull(knownRefs, "knownRefs"));
    }

    @Override
    public boolean isResolvable(String secretRef) {
        return secretRef != null && knownRefs.contains(secretRef);
    }

    private static Set<String> parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        Set<String> values = new LinkedHashSet<>();
        for (String part : Arrays.asList(raw.split(","))) {
            String trimmed = part.trim().toLowerCase(Locale.ROOT);
            if (!trimmed.isEmpty()) {
                values.add(trimmed);
            }
        }
        return values;
    }
}
