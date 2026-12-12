package io.ecochain.weaver.mcp.controller;

import org.springframework.core.env.Environment;

/**
 * Starter 只接管 Spring AI WebMvc STREAMABLE。默认 SSE 或其它协议不是本过滤器的端点
 */
public final class McpStreamableTransportSupport {

    static final String PROPERTY = "spring.ai.mcp.server.protocol";
    static final String STREAMABLE = "STREAMABLE";

    private McpStreamableTransportSupport() {
    }

    /**
     * 启用 Starter 时必须显式是 STREAMABLE。缺省 SSE 表示 Spring AI 自己的 SSE 端点，本 Starter 不保护它
     *
     * @param environment 配置来源；不可空
     * @return 通过校验后的标记对象
     */
    public static McpStreamableTransportSupport requireStreamable(Environment environment) {
        String protocol = environment.getProperty(PROPERTY);
        if (protocol == null || protocol.isBlank()) {
            throw new IllegalStateException(
                    "mcp.controller requires " + PROPERTY + "=" + STREAMABLE
                            + "; Spring AI defaults to SSE, which this starter does not take over");
        }
        if (!STREAMABLE.equalsIgnoreCase(protocol.trim())) {
            throw new IllegalStateException(
                    "mcp.controller requires " + PROPERTY + "=" + STREAMABLE
                            + "; " + protocol.trim() + " is not protected by this starter");
        }
        return new McpStreamableTransportSupport();
    }
}
