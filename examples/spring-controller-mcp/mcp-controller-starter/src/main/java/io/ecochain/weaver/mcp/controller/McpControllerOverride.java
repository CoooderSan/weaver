package io.ecochain.weaver.mcp.controller;

import java.util.Map;

/**
 * 单个接口的工具名、说明或隐藏覆盖
 * <p>
 * 生产工具名必须写在这里，避免类名或方法名一改就把 Deployment 的 toolAllowlist 弄断
 */
public record McpControllerOverride(String path, String name, String description, Boolean hidden,
                                    Map<String, String> parameterDescriptions, String method) {

    /**
     * 补齐可空字段，避免调用方再判空
     *
     * @param path 映射路径模板，必须与 RequestMapping 模板完全一致；可空，空则不会命中
     * @param name 钉死的 MCP 工具名；可空，空则用默认名
     * @param description 工具说明；可空
     * @param hidden true 时即使命中 include 也不暴露；可空
     * @param parameterDescriptions 参数名到说明；可空
     * @param method HTTP 方法；可空，空则同一路径模板上的每个已选方法都适用
     */
    public McpControllerOverride {
        parameterDescriptions = parameterDescriptions == null ? Map.of() : Map.copyOf(parameterDescriptions);
    }
}
