package io.ecochain.weaver.examples.catalog;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 既有 HTTP API。是否暴露由 mcp.controller 的 include / exclude / methods 决定，Controller 本身不写工具注解
 */
@RestController
public class QuoteController {

    private final QuoteService quotes;

    /**
     * @param quotes 目录业务；不可空
     */
    public QuoteController(QuoteService quotes) {
        this.quotes = quotes;
    }

    /**
     * @param sku 路径中的目录编码
     * @return 报价。调用前必须已经通过目录鉴权
     */
    @GetMapping("/api/quotes/{sku}")
    public Quote getQuote(@PathVariable("sku") String sku) {
        return quotes.find(sku);
    }

    /**
     * 写接口即使落在 include 里，默认 methods 也只有 GET，因此不会变成工具
     *
     * @return 固定的拒绝写入标记
     */
    @PostMapping("/api/quotes/import")
    public Map<String, String> importQuotes() {
        return Map.of("status", "written");
    }

    /**
     * 管理接口在 exclude 中，不会进入 MCP 白名单
     *
     * @return 固定的合成状态
     */
    @GetMapping("/api/admin/audit")
    public Map<String, String> audit() {
        return Map.of("status", "hidden");
    }

    /**
     * 进程探活，不在白名单路径里
     *
     * @return 固定的存活状态
     */
    @GetMapping("/health")
    public Map<String, String> health() {
        return Map.of("status", "up");
    }
}
