package io.ecochain.weaver.mcp.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;

/**
 * 一个已决定暴露的接口：工具名，以及它对应的 HTTP 调用
 */
public record ToolSpec(String name, String description, String httpMethod, String path, List<ToolParameter> parameters,
                       String beanType, String methodSignature) {

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * 会出现在工具入参里的路径、查询或 JSON 请求体参数
     *
     * @param name 参数名
     * @param type JSON Schema 类型，数组为 {@code array}，JSON 体对象为 {@code object}
     * @param description 给人看的说明，可为空串
     * @param required 是否必填
     * @param location {@code path}、{@code query} 或 {@code body}
     * @param itemsType 数组元素的 JSON Schema 类型；非数组时为 null
     */
    public record ToolParameter(String name, String type, String description, boolean required, String location,
                                String itemsType) {
    }

    /**
     * @return MCP 工具的 inputSchema，含路径、可建模查询和已支持的 JSON 体
     */
    public String jsonSchema() {
        ObjectNode schema = JSON.createObjectNode();
        schema.put("type", "object");
        schema.put("additionalProperties", false);
        ObjectNode properties = schema.putObject("properties");
        ArrayNode required = schema.putArray("required");
        for (ToolParameter parameter : parameters) {
            ObjectNode property = properties.putObject(parameter.name());
            property.put("type", parameter.type());
            property.put("description", parameter.description() == null ? "" : parameter.description());
            if ("array".equals(parameter.type())) {
                ObjectNode items = property.putObject("items");
                items.put("type", parameter.itemsType() == null ? "string" : parameter.itemsType());
            }
            if (parameter.required()) {
                required.add(parameter.name());
            }
        }
        return schema.toString();
    }
}
