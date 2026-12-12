package io.ecochain.weaver.examples.fixtures;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 比 /api/quotes/{sku} 更具体的 GET。不在示例组件扫描里，只由回归测试导入
 */
@RestController
public class LiteralWidgetController {

    public static final AtomicInteger hits = new AtomicInteger();

    /**
     * @return 若被工具误执行，正文里会出现 dropped-handler
     */
    @GetMapping("/api/quotes/widget")
    public Map<String, String> widget() {
        hits.incrementAndGet();
        return Map.of("name", "dropped-handler");
    }
}
