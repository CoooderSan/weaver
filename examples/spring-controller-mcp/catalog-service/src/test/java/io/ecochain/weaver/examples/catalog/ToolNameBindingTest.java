package io.ecochain.weaver.examples.catalog;

import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 两条映射得到同一个工具名时，启动必须失败
 */
class ToolNameBindingTest {

    /**
     * 精确覆盖把两条 GET 都命名为 same_tool，扫描应抛出重复名
     */
    @Test
    void duplicateToolNamesFailStartup() {
        assertThatThrownBy(() -> {
            try (ConfigurableApplicationContext ignored = new SpringApplicationBuilder(CatalogApplication.class)
                    .run(
                            "--server.port=0",
                            "--mcp.controller.include[0]=/api/**",
                            "--mcp.controller.exclude[0]=/does-not-match",
                            "--mcp.controller.overrides[0].path=/api/quotes/{sku}",
                            "--mcp.controller.overrides[0].method=GET",
                            "--mcp.controller.overrides[0].name=same_tool",
                            "--mcp.controller.overrides[1].path=/api/admin/audit",
                            "--mcp.controller.overrides[1].method=GET",
                            "--mcp.controller.overrides[1].name=same_tool")) {
                // 启动成功才走到这里
            }
        }).cause().hasMessageContaining("duplicate mcp tool name 'same_tool'");
    }
}
