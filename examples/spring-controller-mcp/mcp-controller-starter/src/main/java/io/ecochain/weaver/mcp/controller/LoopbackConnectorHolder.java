package io.ecochain.weaver.mcp.controller;

import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestWrapper;
import jakarta.servlet.http.HttpServletRequest;
import org.apache.catalina.connector.Connector;
import org.apache.catalina.connector.Request;
import org.apache.coyote.http11.AbstractHttp11Protocol;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;

import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * 仅绑定 127.0.0.1 的 Tomcat 附加 connector，给回环 HTTP 用独立执行资源
 * <p>
 * Spring AI 1.1.8 WebMvc STREAMABLE 的 POST 会在 Servlet 线程上 {@code Mono.block()}。
 * 回环若再占用同一个连接器线程池，单线程时会自死锁。附加 connector 与主 connector 共用
 * Service，因此不能只凭 127.0.0.1 把这个口当成内部专用；入口要用容器看到的真实 connector
 * 来区分。这条附加口只提供明文 HTTP，不配置 TLS，也不绑定外部地址；公共入口的
 * {@code server.address} / TLS 与它无关。非嵌入式 Tomcat 不支持这条隔离，也不宣称 Jetty / Undertow
 */
public final class LoopbackConnectorHolder {

    private final Connector connector;

    /**
     * @param maxThreads 回环连接器自己的最大线程数，与回环并发上限对齐；小于 1 时按 1
     */
    public LoopbackConnectorHolder(int maxThreads) {
        Connector extra = new Connector(TomcatServletWebServerFactory.DEFAULT_PROTOCOL);
        extra.setPort(0);
        // 必须先拿到 HTTP/1.1 协议处理器才能绑 127.0.0.1；否则会留下未设回环地址的入口
        if (!(extra.getProtocolHandler() instanceof AbstractHttp11Protocol<?> protocol)) {
            throw new IllegalStateException(
                    "mcp loopback connector requires HTTP/1.1 protocol handler to bind 127.0.0.1");
        }
        try {
            protocol.setAddress(InetAddress.getByName("127.0.0.1"));
        } catch (UnknownHostException failure) {
            throw new IllegalStateException("mcp loopback connector requires 127.0.0.1", failure);
        }
        int threads = Math.max(1, maxThreads);
        protocol.setMaxThreads(threads);
        protocol.setMinSpareThreads(1);
        // 多余连接不在 accept 队列里无限等；MCP 入口过载由 503 给出清晰结果
        protocol.setAcceptCount(threads);
        this.connector = extra;
    }

    /**
     * @return 尚未加入 Tomcat 的附加 connector；不可空
     */
    public Connector connector() {
        return connector;
    }

    /**
     * @return 启动后的本机端口；未绑定为 -1
     */
    public int localPort() {
        return connector.getLocalPort();
    }

    /**
     * 用容器实际接到请求的 connector / 本地端口判断，不读 Host、Forwarded 等客户端头
     *
     * @param request 当前请求；可空
     * @return true 表示这个请求是从附加 connector 进来的
     */
    public boolean received(HttpServletRequest request) {
        if (request == null) {
            return false;
        }
        Connector seen = catalinaConnector(request);
        if (seen != null) {
            return seen == connector;
        }
        int bound = connector.getLocalPort();
        return bound > 0 && request.getLocalPort() == bound;
    }

    /**
     * 剥掉应用包装后读取 Tomcat 自己的 connector。读不到时由 {@link #received} 退回本地端口
     *
     * @param request 当前请求；不可空
     * @return 容器 connector；不是 Tomcat 请求时为 null
     */
    private static Connector catalinaConnector(ServletRequest request) {
        ServletRequest current = request;
        while (current instanceof ServletRequestWrapper wrapper) {
            current = wrapper.getRequest();
        }
        if (current instanceof Request catalina) {
            return catalina.getConnector();
        }
        return null;
    }
}
