# Changelog

本文件记录用户可见的变更。格式参考 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，
版本号遵循 [Semantic Versioning](https://semver.org/lang/zh-CN/)。

## [Unreleased]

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
