# Spring Controller → MCP → Weaver

Chinese: [README.md](README.md).

Expose existing Spring MVC controllers as MCP tools. Business methods and the servlet filter chain stay the same. A Weaver agent calls them through the existing Deployment `mcpServers` field.

```xml
<dependency>
  <groupId>io.ecochain.weaver</groupId>
  <artifactId>mcp-controller-starter</artifactId>
  <version>0.1.0-SNAPSHOT</version>
</dependency>
```

`mcp-controller-starter` is a standalone Maven module. Its parent is Spring Boot `3.5.3` from Maven Central. It is **not published to Maven Central** yet; merging this example does not close [#19](https://github.com/CoooderSan/weaver/issues/19).

## Transport contract

When `mcp.controller.enabled=true`, `spring.ai.mcp.server.protocol` **must** be `STREAMABLE`. Spring AI 1.1.8 defaults to SSE. This starter does not take over the SSE endpoint and does not claim to protect it. Startup fails clearly for SSE or any other protocol. Disabling the starter leaves the host's own SSE alone.

The public MCP path is the exact `spring.ai.mcp.server.streamable-http.mcp-endpoint` value (default `/mcp`). Trailing slashes are kept if configured. Wildcards and missing leading `/` fail startup.

## Loopback

Calls are plain HTTP to an extra Tomcat connector bound only to `127.0.0.1`. That connector is not TLS and not an extra public port. Requests without a process-issued call ticket are rejected. The original FilterChain still runs.

`mcp.controller.loopback-concurrency` is the public MCP in-flight limit (503 when exhausted). `mcp.controller.loopback-threads` is the extra connector worker count (defaults to the same value). A smaller thread count can queue loopback HTTP; after dequeue, the ticket deadline is checked **before** the controller runs. Client disconnect is not the authority.

Timeout before the controller starts has no side effects for that call. After it starts, the result is unknown and must not be retried blindly. This starter does not claim idempotency. One MCP `tools/call` still executes the controller at most once when it is allowed to start.

## Host and Origin

Default `mcp.controller.allowed-hosts` is `127.0.0.1`, `localhost`, `::1`. That is the loopback Host clients send to a local process. A configured `allowed-hosts` list **replaces** that default; it does not append. Keep `127.0.0.1` in the list if local clients still need it.

| Deployment | What to set |
| --- | --- |
| Local loopback | defaults; public URL `http://127.0.0.1:<port>/mcp` |
| LAN / VM | `allowed-hosts` = the hostname or address in the client `Host` header |
| Kubernetes | `allowed-hosts` = Service/Ingress name the client uses; do not trust `X-Forwarded-*` |
| Reverse proxy | set `allowed-hosts` to the outer Host the proxy forwards unchanged, or have clients talk to the app Host directly |

Missing `Origin` is allowed (non-browser MCP clients). A present Origin must be a valid http/https origin. **Same-origin with this connector is always allowed.** `allowed-origins` adds extra browser origins. Empty Origin and the literal `null` origin are rejected. `X-Forwarded-*` / `Forwarded` are not authoritative.

## Residual risk

Spring AI 1.1.8 still pulls `mcp-core` **0.18.3**. GHSA-8jxr-pr72-r468 is fixed in mcp-core 1.0.0. This starter keeps Host/Origin checks and does **not** claim that advisory is gone.

## Build

```bash
./mvnw -B -f examples/spring-controller-mcp/pom.xml verify
./mvnw -B -f examples/spring-controller-mcp/pom.xml verify -Dspring-boot.version=3.5.16
```
