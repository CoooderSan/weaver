package io.ecochain.weaver.examples.catalog;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 目录服务示例：已有 Controller 经 mcp-controller-starter 暴露给 Weaver
 */
@SpringBootApplication
public class CatalogApplication {

    /**
     * @param args 进程参数；可空
     */
    public static void main(String[] args) {
        SpringApplication.run(CatalogApplication.class, args);
    }
}
