package io.ecochain.weaver.examples.fixtures;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 另一条报价路由，用来证明过宽的 override 路径不会改掉它的工具名
 */
@RestController
public class ExtraQuoteController {

    /**
     * @return 固定正文，测试只关心工具名
     */
    @GetMapping("/api/quotes/extra")
    public Map<String, String> extra() {
        return Map.of("name", "extra");
    }
}
