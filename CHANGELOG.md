# Changelog

本文件记录用户可见的变更。格式参考 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，
版本号遵循 [Semantic Versioning](https://semver.org/lang/zh-CN/)。

## [Unreleased]

### Changed

- **Protected rollouts**. Managed Pi Hosts wait for the platform lineage before listening. The Operator checks replica identity and compatibility before routing. Shared Hosts forward cancellation through PostgreSQL across both cutovers. Admission retries temporary approval read errors. The Pi execution port distinguishes definitive refusals from temporary ones. Compatibility builds install dependencies as node in a writable stage.

- **Runtime admission and upgrades**. Managed declarative Runs require confirmed policy limits. Recovery and new Runs recheck extension approval. Rebuild and reapprove preview code bundles missing the harness version in their manifest. Protected rollouts require a lane-aware Service and temporary preview capacity. Apply Flyway V44 before retrying exhausted shared builds through the platform.

- **Runtime recovery**. Shared admission requires a confirmed platform receipt. An explicit rejection after a proven pre-acceptance retry can settle the Run. Missing inactive snapshots are evicted. Host draining waits for outstanding terminal callbacks and can resend the original result on a restart with the same data directory.

- **Shared Runtime compatibility** (#77, #78). The legacy Builder prepares the install manifest from the merged lock and checks existing platform pins. A late build stays in history. Only the Operator polling a matching current version can update the Runtime image. For Flyway V43, quiesce old writers and the old Operator first. Migrate the API, check the repaired target, then start the new Operator before the builders. See the [upgrade steps](runtime-operator/docs/contract.md#存量升级与-v43-修复).

- **Key call history**: a Key detail lists its Runs newest first with time, target Deployment, and 成功 / 失败 / 无权限. The Run list and detail use the same stored authorization outcome, including before Runtime dispatch or when events are unavailable. Run detail shows the current Key alias and ID, then Weaver authorization followed by Runtime execution when allowed. A denied Run shows 鉴权拒绝、未派发 and folds the authorization-denied event for troubleshooting, omitting the synthetic start event. Missing or unknown credentials show 无权限 with an empty caller. Local profile only. Flyway `V38__invoker_run_history_index`.
- **Runs list**: shows the same Key call outcome as Run detail, including 无权限 for an authorization denial. The status filter continues to use platform lifecycle status.

### Added

- **Runtime operations**. Optional pre-update drain guards for Operator-managed rollouts, bounded recovery for interrupted builds, read-only retention planning, and explicit historical image selection. External registry deletion remains an operator decision.
- **DSH acceptance**. An explicitly enabled local-only probe exercises the Direct Host protocol with the real DSH CLI and a synthetic model.

- **Independent Pi tool bundles** (#83). A trusted Agent project can package its own production dependencies with `weaver-pack`. An opted-in Host checks the approved digest at admission and before execution, caches verified snapshots, runs each extension in a separate Node Worker, and records `agent.artifact.loaded`. The original declarative flow remains available. See the [rollout and test guide](docs/independent-agent-release.md).
- **Independent artifact cluster continue** (#81). A disposable Host replacement with emptyDir cache must download the artifact again (`cache.misses`); the next turn on that Pod hits the cache. Publishing an Agent artifact leaves the public Host `catalogDigest` and `runtimeReleaseDigest` unchanged. Runbook: [issue-81-verification.md](docs/issue-81-verification.md).
- [Decision support](contracts/platform/decision-support.md) for scoped, append-only
  evidence across runs and PostgreSQL-backed candidate queries.
  Existing Run contracts are unchanged.

- **Call key disable and delete**: a Key can be disabled and enabled without rotating its secret, or deleted. Disable keeps the key in the list as 已禁用, rejects new invocations with HTTP 401 and 无权限, and leaves bindings, history, and in-flight Runs in place. Enable accepts the same secret. Regenerate is refused until the key is enabled. Delete confirms, removes the key from the list, revokes the current secret, and removes grants. It does not cancel in-flight Runs or hide an existing Run; the caller line still shows the alias and id stored for that call. Local profile only. Flyway `V39__invoker_disable_and_delete`.
- **Call key console**: an independent 调用 Key page lists aliases, creates one `wvk_` (shown once), renames the alias, regenerates by revoking every previous credential, and binds or unbinds Deployments. `GET /api/v1/invokers` is newest-first. The list and detail APIs show the current credential as a masked four-character hint. Existing credentials get a hint after regeneration. `PUT /api/v1/invokers/{id}` renames only. `POST .../credentials/rotate` revokes prior hashes and issues one new secret; `POST .../credentials` returns 409 when a credential is already active. `DELETE .../deployments/{deploymentId}` removes the grant and does not cancel in-flight Runs. Deployment detail lists bound keys read-only. Integrator examples use `POST /api/v1/invocations/.../runs` with `X-Weaver-Invoker-Credential`. Local profile only; not production key distribution. Flyway `V35__invoker_rotate_and_unbind` and `V36__invoker_credential_hint`.
- **Key call history**: a Key detail lists only that Key's Runs, newest first, with time, target Deployment, and 成功 / 失败 / 无权限. There is no search, pagination, or extra filter. `GET /api/v1/invokers/{id}/runs` returns no secrets. Opening one of those Runs shows the same three-state in the top-bar status: 无权限 is an auth denial (unbound 403, or a revoked or invalid secret 401), 失败 is only after authorization passed (including cancellation), and an in-flight Run keeps its own status. The call-chain sidebar is replaced for a Key-initiated Run and stays hidden until events confirm the Run was not started by a Key, including while events are loading or failed. The caller line is the current alias plus id; renaming the alias updates the display and does not rewrite stored evidence. Runs from before an unbind stay listed and are not cancelled. Local profile only. Flyway `V38__invoker_run_history_index`.
- **External invocation credentials and call-chain audit**: HTTP callers use `POST /api/v1/invocations/by-id|by-key/.../runs` with `X-Weaver-Invoker-Credential`. Allow and deny persist one Run chain (caller, then-authorization, intercepts) without secrets. Missing/invalid credentials are 401; unbound is 403. Management `POST /api/v1/runs` stays `PLATFORM_USER`. Flyway `V33__run_caller_evidence` and `V34__invoker_credentials` (S1 latest is V32). The Pi durable host records Weaver-boundary `tool.call.completed` after an actual `tools/call`. Host-attempted `tool.authorization.denied` is recorded when execute-time `assertCallAllowed` fails, or when a structured model `toolCall` name exactly matches a listed-but-unregistered `mcp__{id}__{name}` at the Generation offered-set lookup. Uncertain unknown names, nested Code Mode `does not exist` (never reaches Weaver), MCP `isError`, and ordinary transport failure are not Weaver denials. Unauthorized tools are not registered or listed in ALL_TOOLS. Tool audit is enqueued onto the Run and flushed through the existing callback; a callback POST is not a precondition of tool success. Same-Run flushes are serialized and ACK only the confirmed batch. Remote MCP transport failures, if audited, use a fixed `transportClass` without upstream text. Discovery-time allowlist filtering is `filter-only` on `run.started.authorizationScope` (allowlist and `registeredTools` only; hidden listed names stay in Host memory and are not invoker-readable) and is not a call denial. Lookup deny requires a unique `mcp__{id}__{name}` that is not also a registered qualified name; underscore-split collisions and unknown names are not audited. Entry Deployment 401/403 stays `invocation.authorization.denied` with no host. Agent evals still require `WEAVER_TOKEN` for Runtime metadata; optional `WEAVER_INVOKER_CREDENTIAL` only switches create/get Run onto the invoker entry. `verify-weaver-run.mjs` uses management Bearer only to prepare fixtures and bind an invoker, then creates and reads the target Run with the invoker credential.
- **Agent case regression evals** (`tools/agent-evals`): a standalone vitest-evals
  harness that selects a test Deployment and re-runs a fixed synthetic suite through
  the Weaver Run API. Cases assert status and output; MCP cases also require
  `lookup_synthetic` call records attributed at `tools/call` time from the runtime
  `X-Weaver-Run-Id` header, plus the tool result `source` (`weaver-agent-evals`) in
  the answer so restating the input record id is not a pass. Failures after a Run
  is created keep the known Run ID, Deployment Revision, details link, and reason;
  missing IDs are not invented. Suite reports pin one Deployment Revision per batch,
  require a Run-bound `runtimeId`, and do not treat a live registry `adapterVersion`
  as proven execution evidence. `--retry` keeps only the final attempt per case
  (earlier attempts stay on `attempts`). An unhandled suite error is never reported
  as all-green. Missing MCP configuration is `[NOT EXECUTED]`, not a pass. Fork
  workers read the process environment; credentials are not copied into serializable
  Vitest `test.env`. `?runId=` on the test MCP recorder only filters `/__eval__/calls`
  reads and cannot stamp `tools/call` attribution. The Vitest 180s `testTimeout`
  covers create POST (including `waitSeconds` up to 30s and its body), Run GET/poll,
  MCP record reads, and a cleanup/report reserve. Create and poll share one remaining
  budget; `waitSeconds` is truncated to remaining whole seconds. After a Run id is
  returned it is kept on later failure; a create that never returns an id does not
  invent one. Polling does not GET past the deadline. MCP record HTTP/body reads are
  bounded by leftover case budget; a missing record is a fail, not a pass.
- **Pi durable host Run attribution**: `tools/pi-durable-host-admission` sends
  `X-Weaver-Run-Id` only on `tools/call` when `WEAVER_MCP_SEND_RUN_ID` lists an
  `id=url` pair whose id and normalized URL both match that `mcpServers` entry
  (`registerMcpTools(..., { runId })`). A bare id is not opt-in. Default is off,
  including other remotes on the same host and the same id pointed at a different
  URL. `auth.headers` cannot set the reserved header. Requests that carry the Run
  ID do not follow redirects. `initialize` / `tools/list` / teardown never receive
  the header. Recovery uses the same env. This does not add destinations.

### Added

- **Spring Controller → MCP** `examples/spring-controller-mcp`：可独立构建的 `mcp-controller-starter`
  按 `mcp.controller` 的 include / exclude 和默认仅 GET 的方法白名单暴露接口，工具名可用 overrides 钉死。
  调用是到 `127.0.0.1` 实际端口的回环 HTTP，因此原过滤器、参数绑定和鉴权都会执行，并转发 Authorization。
  示例 `catalog-service` 使用 Spring Boot 3.5.3 与 Spring AI 1.1.8。Weaver 侧只填现有 Deployment `mcpServers`

### Fixed

- **会话重试**（#44）创建会话或发送消息后，如果未收到响应，控制台会用原请求和幂等键重试。重试遇到鉴权失败时仍保留原请求。轮询确认消息已受理后即可继续输入，迟到的响应不会清空新草稿。修改内容或主动再次发送相同消息仍会发起新一轮。
- **Call key upgrades** keep the newest active credential per Key, breaking timestamp ties by credential ID, and revoke older credentials without rewriting their hashes. Flyway `V37__revoke_superseded_invoker_credentials`.

- **Call key setup** keeps the created Key when issuance needs retrying, shows saved Deployment grants after partial binding, and keeps the one-time secret available during refresh errors.

- **Mobile navigation**: keeps labels on one line and leaves room to scroll the full Key detail integration example above the bottom navigation.

- **Agent evals** `tools/agent-evals`：invoker 按 Deployment ID 创建 Run 会带上 `waitSeconds`（原先只给 by-key）。文档中的 invoker 读回改为实际的 `GET /api/v1/runs/{id}` 加凭证头，不再写成 `/api/v1/invocations/by-key|by-id`。MCP 用例只复述输入 recordId 不再通过，必须出现工具结果 `source=weaver-agent-evals` 且 `tools/call` 归属只认 `X-Weaver-Run-Id`。`cases/baseline.suite.json` 由 `src/cases.ts` 生成。配方 `recipes/eval-deployment.mjs` 在同一测试 Deployment 上一次跑满两条问候和一条 `lookup_synthetic`
- **MCP 桥接** `tools/pi-durable-host-admission`：streamable 会话默认每次 RPC 后用
  `HTTP DELETE` 加 `mcp-session-id` 释放。服务端返回 405 表示不支持主动关闭，已经成功的 `tools/list`
  仍保留。进行中的 POST 使用 Run 的取消信号，释放会话时改用新的信号。
  工具结果带上 MCP 的 `isError`，且不附带没有 schema 的 `structuredOutput`。
  发现期入口 403 打拒绝日志后仍 fail-closed 为空列表。Issue #22 工具审计只在实际 execute 之后写入，发现期过滤不记 denied
- **Controller MCP**：回环门禁在 DispatcherServlet 选定最终 handler 之后、业务方法之前执行，
  覆盖 RouterFunction 等更高优先级的映射。工具名按路径模板和 HTTP 方法精确绑定，重名直接失败。
  MCP 入口保持容器原 Servlet FilterChain；回环 HTTP 使用仅绑定 `127.0.0.1` 的 Tomcat 附加 connector
  和独立线程池，避免与 Spring AI 1.1.8 WebMvc `Mono.block()` 抢同一条公共入口线程。
  附加入口按容器真实 connector / 本地端口识别，没有有效绑定的请求 fail-closed，不能当全站 HTTP 口。
  协议处理器不是 HTTP/1.1 时启动失败，避免留下未绑回环地址的 connector。
  非嵌入式 Tomcat 在启用该集成时 fail-closed。过载由入口名额立即 503，随后可再接新请求。
  Streamable HTTP GET 监听流由流本身结束，回环显式 `Redirect.NEVER` 且仅 2xx 视为成功（3xx 失败）。
  路径段用 URI 路径编码，exclude 同时约束路由模板和实际请求路径。
  入选的 `@RequestBody` 必须是可建模的 JSON，否则扫描期失败，不会无 body 执行；查询数组必须是 JSON 数组，空数组仍发出参数。
  启用 Starter 时必须显式 `spring.ai.mcp.server.protocol=STREAMABLE`，默认 SSE 和其它协议拒绝启动，不宣称保护未接管的端点。
  公共 MCP 入口与 `mcp-endpoint` 原值共用精确路径（显式尾斜杠保留，通配模式启动失败）。同源 Origin 始终可用，`allowed-origins` 再叠加额外源，不把转发头当权威，缺 Origin 的非浏览器客户端仍可进入。
  查询编码把字面 `+` 写成 `%2B`，避免 `C++` 被解成空格。回环先核对映射与真实附加连接器，再在放行 handler 前原子把票据标为已开始。Callable / CompletableFuture 的 ASYNC 再派发只允许本请求已 STARTED 的同一张票据，不得再次 tryStart，也不得只凭 DispatcherType 开口。超时路径先作废尚未开始的票据（含服务端已 EXPIRED），再取消 HTTP 交换；已经开始或无法证明未执行的传输失败则结果未知、不得盲重试，不承诺回滚。
  实际依赖是 Spring AI 1.1.8 → mcp-core 0.18.3，未单独升级到 1.0.0；入口防护不能宣称 GHSA-8jxr-pr72-r468 已根除。
  回环响应有界且有时限；非 2xx 只报告状态。错误不含内部 URL；`methods` 规范成大写并拒绝无效动词。
  示例 CSRF 豁免精确 `mcp-endpoint` 与 `/api/**`。附加 connector 仅 127.0.0.1 明文 HTTP，与公共入口 TLS 分开。
  调用已经拿到结果后，会话 DELETE 的 405 / 404 视为可接受；其它失败只单独记录，不丢掉正文或 `isError`
- **声明式发布**：`tools` 只表示预置能力，空列表不能声明额外名字。远程 MCP 仍受主线约束：
  `agent.tools` 与 Deployment `toolAllowlist` 取交集；空的 `agent.tools` 不注册远程工具。
  目录联调用隔离演示 composition 显式声明 `mcp__catalog__get_quote`，不把空列表改成默认放行。
  默认 composition 若仍写 `tools: []` 加远程工具，等待维护者政策决策。Starter 尚未发布 Maven Central，合入不关闭 #19

## [0.1.1] - 2026-12-01

首个公开快照。仓库以 Apache-2.0 授权，不含内部部署地址、私有镜像仓库与业务实现。

### Added

- **控制面** `apps/platform-api`：Java 21 / Spring Boot。Agent 元数据与不可变版本、Deployment、
  Run、审计、外部调用 API，以及 PostgreSQL 持久化与 Flyway 迁移
- **控制台** `apps/platform-web`：React 界面，支持中英文
- **Agent 交付 SDK** `packages/agent-release`：Agent 文档、schema 与校验
- **执行契约** `packages/runtime-adapter-contracts`：控制面与 runtime 之间的通用执行契约
- **Pi runtime host** `tools/pi-durable-host-admission`：基于 pinned `pi-durable` 的持久化执行面，
  提供多轮会话、PostgreSQL 存储、轮次租约、MCP 桥接与崩溃恢复
- **runtime operator** `runtime-operator/`：Go 实现的 lockfile operator 与 BuildKit builder Job
- **准入证据** `docs/pi-durable-admission-checklist.md`、`docs/pi-durable-admission-packet.json` 等：
  记录 pinned Pi 包的来源、依赖闭包与准入门禁
- **架构决策记录** `docs/adr/`

### Notes

- 业务 Agent、Ops extension 与发布语义由独立的协作仓提供，不在本仓库范围内。
- 共享 Native E2E 需要 Docker 与 PostgreSQL 16；日常开发用单元测试与契约测试即可。
