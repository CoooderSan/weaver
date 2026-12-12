package io.ecochain.weaver.examples.fixtures;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.ServerResponse;

import java.util.concurrent.atomic.AtomicInteger;

import static org.springframework.web.servlet.function.RequestPredicates.GET;
import static org.springframework.web.servlet.function.RouterFunctions.route;

/**
 * 与已登记的 GET /api/quotes/{sku} 重叠。RouterFunctionMapping 的顺序更小，直接 HTTP 会先选中它
 */
@Configuration
public class OverlappingQuoteRouter {

    public static final AtomicInteger hits = new AtomicInteger();

    /**
     * @return 重叠在 widget 上的路由。被调用时计数，证明它真的执行了
     */
    @Bean
    public RouterFunction<ServerResponse> overlappingQuoteRoute() {
        return route(GET("/api/quotes/widget"), request -> {
            hits.incrementAndGet();
            return ServerResponse.ok().body("router-overlap");
        });
    }
}
