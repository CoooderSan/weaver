package io.ecochain.weaver.examples.catalog;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 目录查询的业务实现。MCP 工具不复制这段逻辑，只负责回到 Controller
 */
@Service
public class QuoteService {

    private final AtomicInteger invocations = new AtomicInteger();

    /**
     * @param sku 目录编码；未知编码返回 404
     * @return 合成报价
     */
    public Quote find(String sku) {
        invocations.incrementAndGet();
        if (!"widget".equals(sku)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "unknown sku");
        }
        return new Quote(sku, "Demo widget", 1250);
    }

    /**
     * @return 业务方法被实际进入的次数，用来证明鉴权失败时没有绕过 Controller
     */
    public int invocations() {
        return invocations.get();
    }
}
