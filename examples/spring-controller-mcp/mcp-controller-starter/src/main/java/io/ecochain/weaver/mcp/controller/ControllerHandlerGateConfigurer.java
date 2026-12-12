package io.ecochain.weaver.mcp.controller;

import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 把门禁登记到每一个 HandlerMapping，包括比注解映射更优先的 RouterFunctionMapping
 */
public class ControllerHandlerGateConfigurer implements WebMvcConfigurer {

    private final ControllerHandlerGate gate;

    /**
     * @param gate 绑定门禁；不可空
     */
    public ControllerHandlerGateConfigurer(ControllerHandlerGate gate) {
        this.gate = gate;
    }

    /**
     * @param registry MVC 拦截器注册表；不可空
     */
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(gate);
    }
}
