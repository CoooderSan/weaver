# Changelog

本文件记录用户可见的变更。格式参考 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，
版本号遵循 [Semantic Versioning](https://semver.org/lang/zh-CN/)。

## [Unreleased]

### Added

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
