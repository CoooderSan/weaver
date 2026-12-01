# 安全策略

## 报告漏洞

请使用 GitHub 的私密漏洞报告：

<https://github.com/CoooderSan/weaver/security/advisories/new>

**不要**在 issue、讨论区或 PR 里披露未修复的漏洞细节。

请在报告中提供：受影响版本或提交、复现步骤、影响评估（能读到什么、能执行什么）、以及你建议的修复方向。
我们会在 5 个工作日内确认收到，并同步修复计划；修复发布后，如你同意，会在安全公告里致谢。

## 支持范围

| 版本 | 安全修复 |
| --- | --- |
| `0.1.x` | 是 |

项目处于 `0.x`，只有默认分支和最新发布版本接受安全修复。

## 范围

在范围内：

- `apps/platform-api`：控制面 API、审计、外部调用
- `apps/platform-web`：控制台（XSS、鉴权绕过、越权读）
- `packages/runtime-adapter-contracts`、`tools/pi-durable-host-admission`：
  执行契约、Pi runtime host（MCP 桥接、会话存储、输出脱敏）
- `runtime-operator`：lockfile 与镜像构建路径
- 依赖供应链：pinned Pi 包的准入证据见 [`docs/pi-durable-admission-checklist.md`](docs/pi-durable-admission-checklist.md)

不在范围内：

- 上游 Pi 包（`pi-durable`、`pi-ai`、`chord`、`pi-codemode` 等）自身的漏洞 —— 请报给上游项目，我们跟进升级
- 业务 Agent / Ops 发布语义 —— 属于独立的闭源协作仓
- 你自己部署环境的加固问题（集群配置、网络策略、密钥管理）

## 部署方注意事项

Weaver 会把 Agent 执行交给外部 runtime，并持有 provider 凭据。部署时至少做到：

- 用环境变量或外部密钥管理系统注入凭据，不要写进镜像和配置文件
- 控制面 API 不要直接暴露在公网；外部调用走鉴权网关
- 定期轮换 provider token 与 runtime 注册凭据
