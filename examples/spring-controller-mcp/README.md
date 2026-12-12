# Spring Controller → MCP → Weaver

English: [README.en.md](README.en.md)。

把已经写好的 Spring MVC Controller 按白名单暴露成 MCP 工具。业务方法和鉴权链仍是原来的那一套，Weaver Agent 通过 Deployment 上现有的 `mcpServers` 调用。

坐标：

```xml
<dependency>
  <groupId>io.ecochain.weaver</groupId>
  <artifactId>mcp-controller-starter</artifactId>
  <version>0.1.0-SNAPSHOT</version>
</dependency>
```

`mcp-controller-starter` 是独立 Maven 模块，parent 是 Maven Central 上的 Spring Boot `3.5.3`，不挂 Weaver 根 POM，也没有私有仓库。源码包和 javadoc 包会随 `verify` 附上，便于之后发布到 Maven Central。当前制品从本公开仓库构建；Central 发布需要维护者的账号，不在本示例的构建路径里。

思路参考了 [api2mcp4j](https://github.com/TheEterna/api2mcp4j)：不把业务再写一份 `@Tool`。白名单写在 `mcp.controller` 里，调用是到仅绑定 `127.0.0.1` 的 Tomcat 附加 connector 的回环 HTTP。附加 connector 只提供明文 HTTP，不配置 TLS，也不绑定外部地址；公共入口的 `server.address` / TLS 与它无关。附加 connector 与主入口共用应用，因此没有有效绑定的请求会 fail-closed，不能当第二个全站 HTTP 口。公共入口继续走容器原 FilterChain。启用 Starter 时必须显式 `spring.ai.mcp.server.protocol=STREAMABLE`；Spring AI 默认 SSE 以及其它协议会在初始化期失败，本 Starter 不接管、也不保护那些端点。Starter 关闭时不影响宿主自己的 SSE。Spring AI 1.1.8 WebMvc STREAMABLE 没有正式的异步接入；非嵌入式 Tomcat 启用 `mcp.controller` 会启动失败，也不宣称 Jetty / Undertow 支持。

入选路由必须能按 JSON 工具建模：`@RequestBody` 只支持 `application/json` 的 `String` / `Map` / `JsonNode` / 具体对象，multipart 和原始流在扫描期拒绝，不会静默无 body 执行。查询数组必须是 JSON 数组，空数组仍发出查询参数，不省略成“没这个条件”；非对象工具入参直接拒绝。`mcp.controller.methods` 会规范成大写标准动词，无效值拒绝启动。回环从发请求到读完正文受 `loopback-timeout-ms` 约束；排队之后、Controller 执行前核对票据，尚未开始的超时没有这次调用的副作用，已经开始则结果未知、不得盲重试，不宣称幂等。查询值按表单规则编码后再把空格写成 `%20`，因此 `C++` 到达 Controller 仍是 `C++`。非 2xx 直接关闭连接，错误只含状态码，不含内部 URL，也不依赖错误正文。

公共 MCP 入口与 Spring AI 的 `mcp-endpoint` 原值共用一条精确路径（含 context-path；显式尾斜杠会保留，通配模式拒绝启动）。默认 `allowed-hosts` 是 `127.0.0.1` / `localhost` / `::1`。一旦配置 `allowed-hosts` 就是覆盖默认值，不会再自动附上这三项；局域网、K8s 或反代必须把客户端实际发送的 Host 写进去，若本机回环仍要访问则需同时保留 `127.0.0.1`。没有 Origin 头的非浏览器客户端仍可进入；已经出现的 Origin 必须是有效 http/https 源，并与本连接器入口同源（比较 scheme、主机和端口）；`allowed-origins` 再叠加额外源。反代必须显式写白名单，`X-Forwarded-*` / `Forwarded` 不是权威来源。示例 `/mcp` 本身不鉴权；`Authorization` / `X-Catalog-Actor` 里的 `clerk` 只是本地演示允许的合成值，不是真实身份。当前 Spring AI 1.1.8 传递依赖是 `mcp-core` 0.18.3，传输层默认 `ServerTransportSecurityValidator.NOOP`。GHSA-8jxr-pr72-r468 的修复版本是 mcp-core 1.0.0；不能单独覆盖一个传递依赖赌二进制兼容，因此保留入口防护并记录残余风险，不宣称该公告已根除。公共入口若启用 TLS，只作用于那条 connector；回环附加口仍是 127.0.0.1 明文 HTTP，两套入口不要混用转发头。

```yaml
mcp:
  controller:
    enabled: true
    methods: [GET]
    include: ["/api/quotes/**"]
    exclude: ["/api/admin/**"]
    forward-headers: [Authorization, X-Catalog-Actor]
    overrides:
      - path: /api/quotes/{sku}
        name: get_quote
        description: 按 sku 查询目录报价
```

`include` 为空则不暴露任何接口。未写 `forward-headers` 时默认转发 `Authorization`。exclude 优先于 include。`overrides[].hidden: true` 可以强制隐藏。

## 示例在做什么

| 接口 | MCP |
| --- | --- |
| `GET /api/quotes/{sku}` | 工具 `get_quote` |
| `POST /api/quotes/import` | 路径在 include 里，但默认只有 GET，不暴露 |
| `GET /api/admin/audit` | exclude，不暴露 |

示例 `/api/**` 只检查调用方是否带上了本地演示约定的合成值 `clerk`（`Authorization: Bearer clerk` 或 `X-Catalog-Actor: clerk`）。这不是真实鉴权，也不把调用方提供的任意头当成身份证明。没有该合成值时过滤器返回 401，`QuoteService` 不会执行。MCP 端点本身不鉴权，不能靠它保护业务接口。Weaver 演示把 `X-Catalog-Actor` 放在 `mcpServers.auth.headers`，因为平台不允许把 `Authorization` 写进非密 headers。

兼容基线是 **Spring Boot 3.5.3** 与 **Spring AI 1.1.8**。Spring AI 这条 starter 默认协议是 SSE，示例显式设成 `STREAMABLE`，与 Weaver runtime host 的 streamable HTTP 一致。

## 构建

在仓库根目录执行。依赖只从 Maven Central 下载。

```bash
./mvnw -B -f examples/spring-controller-mcp/pom.xml verify
```

较新的 3.5 补丁（这里用 3.5.16）只改示例的 Boot BOM，Spring AI 仍是 1.1.8：

```bash
./mvnw -B -f examples/spring-controller-mcp/pom.xml verify -Dspring-boot.version=3.5.16
```

单独启动目录服务：

```bash
java -jar examples/spring-controller-mcp/catalog-service/target/catalog-service-0.1.0-SNAPSHOT.jar
```

默认监听 `127.0.0.1:8081`，MCP 地址是 `http://127.0.0.1:8081/mcp`。

## 接到 Weaver

先准备控制面和 runtime host（与 `scripts/local-dev.mjs` 相同的本地画像），再跑：

```bash
./mvnw -B -f apps/platform-api/pom.xml -DskipTests package
node examples/spring-controller-mcp/verify-weaver-run.mjs
```

脚本会启动目录服务和 runtime host。当前 host 仍按主线约束：`agent.tools` 与 Deployment `toolAllowlist` 取交集，空的 `tools: []` 不会注册远程工具。联调脚本使用隔离演示 composition，经 `WEAVER_COMPOSITION_TOOLS` 把唯一工具 `mcp__catalog__get_quote` 写入 catalog，再由 `definition.tools`、发布校验和 Deployment `toolAllowlist` 显式声明，不放宽共享生产默认。默认 composition 若仍写 `tools: []` 加远程工具，等待维护者政策决策。然后调用公开的 by-key Run API。平台 Run 详情里的输出应包含 Controller 返回的 `Demo widget`。模型使用 loopback，不需要厂商密钥。PostgreSQL 优先用 Docker；没有 Docker 时使用本机已就绪的 `weaver` 库（`127.0.0.1`，用户和密码都是 `weaver`）。

Deployment 片段：

```json
{
  "id": "catalog",
  "transport": "streamable-http",
  "url": "http://127.0.0.1:8081/mcp",
  "auth": { "headers": { "X-Catalog-Actor": "clerk" } },
  "toolAllowlist": ["get_quote"]
}
```

Agent 文档必须显式写出 `mcp__catalog__get_quote`，并落在该演示 composition 的 `tools` 里；单改 definition、空 `tools: []` 都不能通过控制面 `approvedArtifact`。主线 host 不会仅凭 `remoteMcpSlots` 和 Deployment `toolAllowlist` 在空 `tools` 下注册 `get_quote`。脚本通过公开的 by-key Run API 提交，再从平台 Run 详情读回报价。Pi 里的工具名是 `mcp__catalog__get_quote`。回环执行前会按 DispatcherServlet 的方式核对实际命中的 handler，扫描时丢掉的更具体映射不会被执行。回环 HTTP 打到仅绑定 `127.0.0.1` 的 Tomcat 附加 connector，公共入口继续走容器原 FilterChain，不由 Starter 重建过滤器。非嵌入式 Tomcat 在启用 `mcp.controller` 时 fail-closed。示例里的 `clerk` 身份和 chain sentinel 只用于本地演示。
