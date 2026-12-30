<img src="apps/platform-web/public/favicon.svg" alt="Weaver logo" width="72" />

# Weaver Platform

[![CI](https://github.com/CoooderSan/weaver/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/CoooderSan/weaver/actions/workflows/ci.yml)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)

[English](README.md) | 简体中文

**基于轻量 Pi 运行时的私有部署 Agent 控制面：在你自己的服务器上接入各类 runtime，让现有业务系统可以被 Agent 调用。**

![Weaver 控制台里的两轮会话：第二轮基于第一轮的内容继续](docs/assets/demo-console.gif)

Weaver 负责 Agent 元数据、不可变的 Agent 版本、Deployment、Run、审计和对外调用 API，并把模型执行交给
一个窄 adapter 端口背后的 runtime——目前是**版本钉死的 Pi Runtime**。Weaver 自己不实现第二套
Agent / continuation 协议。

它面向四件事：

- **私有部署**：一个 Java 控制面、PostgreSQL、一个 Node 的 Pi runtime host。不需要云账号，不需要
  Kubernetes，也不需要 CRD（`scripts/local-dev.mjs` 可以在本地拉起整套环境）。
- **像调 API 一样调 Agent**：给 Deployment 绑定一个可读的 invocation key，任何服务一次
  `POST /api/v1/deployments/by-key/{key}/runs` 就能运行 Agent：重试幂等、可选短时同步等待结果、SSE
  事件流、多轮会话。调用方完全不用关心版本、runtime、模型和凭据。
- **接入 runtime**：新 runtime 实现 adapter 端口即可接入，控制面、合同和对外 API 都不用改。
- **改造现有业务系统**：Agent 通过 MCP 访问业务服务，现有 REST 接口直接成为工具，而不是重写成 Agent 代码。

> **状态：实验性预览。** 请把它当作预览版，而不是生产上线的结论。
> 下文中的控制面、执行面和治理能力已经具备；生产加固仍在路线图上。

## 快速开始：Hello World

`scripts/local-dev.mjs` 启动 PostgreSQL（Docker）、Java 控制面和 Pi Runtime，发布不可变的 Hello World
Agent，等 Deployment 通过准入，再通过 `hello-world` 调用键运行。脚本会用同一个幂等键重发请求、
确认两次返回同一个 Run，并打印 Run ID、Deployment Revision、事件类型和 `Hello, world!`。

```bash
# 无需模型密钥，运行一次后关闭示例环境
node scripts/local-dev.mjs --model faux --once

# 可选：已设置 DEEPSEEK_API_KEY 时，使用真实 DeepSeek 模型
node scripts/local-dev.mjs --model real --once
```

模拟模型只在本机运行。首次运行可能需要下载构建依赖和 PostgreSQL 镜像。去掉 `--once` 可保持示例运行，
在启动它的终端按 Ctrl+C 停止。API 和 Runtime 默认监听本机的 `18080` 和 `8092` 端口。如遇冲突，请用
`WEAVER_API_PORT` 和 `WEAVER_HOST_PORT` 指定空闲端口。

## 环境要求

- Node.js `^22.19.0 || >=24.0.0`
- pnpm `9.15.4`
- Java 21 和 Maven Wrapper
- 运行共享原生端到端测试需要 Docker + PostgreSQL 16

## 构建与验证

```bash
corepack enable
corepack prepare pnpm@9.15.4 --activate
pnpm install --frozen-lockfile
pnpm verify                                  # lint + 类型检查 + 测试 + Pi 准入包校验
./mvnw -f apps/platform-api/pom.xml verify   # Java 控制面（Testcontainers、Flyway 迁移）
```

自动化测试是绿的（`pnpm verify`、`./mvnw -f apps/platform-api/pom.xml verify`，以及无需凭据的
runtime host 冒烟套件；真实模型多轮冒烟在配置凭据后加入）。runtime host 仍是准入候选，供应链评审
尚未签字（`docs/pi-durable-admission-checklist.md`）。

## 为什么是 Weaver

受信的 Pi 工具扩展可以独立交付私有依赖。详见[独立制品的构建、准入、换副本验证和回退](docs/independent-agent-release.md)。该能力默认关闭。

Weaver 和版本钉死的 Pi Runtime 已经提供了 Agent 底座：控制面（身份、不可变版本、Deployment、
Run、会话）、执行面（Pi 模型会话：工具循环、continuation、code mode）和治理层（准入、策略、审计、
恢复）。你可以在这之上构建业务 Agent——领域工具、prompt 和 schema——而不必重建这些层。它仍然是实验性预览，
生产加固还在路线图上。

底座目前提供的能力：

- **不可变交付**：Agent 版本以 digest 寻址且不可变；任何改动都是新版本，不会修改线上制品。
- **受信准入**：Deployment 在受限策略下把一个精确版本绑定到兼容的 runtime，拿到准入凭据（admission
  receipt）后才能运行。
- **持久审计与恢复**：每次 Run 都是按游标排序的事件、证据和产物记录；运行中崩溃会恢复并交付结果，而不是
  丢失；多轮会话可以跨 Run、跨副本持续。
- **对外调用**：稳定的 `/api/v1` API，任何服务都能运行 Agent，不必关心它怎么编写、由哪个模型执行。
- **可接入的 runtime**：模型和 runtime 位于与具体厂商无关的 adapter 端口之后。目前只交付了 Pi；接入其他
  runtime 是写一个 adapter，而不是改平台。
- **MCP 集成**：Deployment 声明 MCP server（URL + 工具白名单），runtime 把它们桥接成工具，Agent 不用改
  Weaver 就能访问现有业务系统。现在任意 MCP server 都可以接。Spring 服务可以用
  `examples/spring-controller-mcp` 里的 `mcp-controller-starter` 把选定的既有 Controller 暴露为工具，
  调用仍进入原 Controller 和鉴权链。凭据始终由宿主持有，不会出现在 Agent 文档或 Run 输入里。

## 功能一览

**发布与版本**

- 声明式 Agent 文档（prompt、tools、输入/输出 schema），绑定 runtime release 的 digest。
- 版本以 digest 寻址；数据库 trigger 拒绝任何修改和删除。
- 模板库（草稿 → 版本 → 发布），发布接口幂等。

**部署与准入**

- Deployment 在受限策略（超时、token 上限）下把版本绑定到 runtime。
- 准入任务（`pending` / `ready` / `unknown` / `rejected`）带准入凭据、fencing 租约和重试；runtime host
  也有自己的准入凭据和血统记录。

**调用**

- invocation key、幂等创建 Run、可选同步等待、SSE 事件流、取消、Run 血统查询。
- 多轮会话：创建时冻结 revision，每轮提交幂等，每个会话有独立的事件流。

**执行与恢复**

- 与厂商无关的 adapter 端口；目前交付的基座是 pi-durable runtime host。
- 基于 outbox 的派发、带 generation 隔离的恢复候选、幂等的 runtime 回调与冲突审计。
- 轮次租约保证同一会话不会两轮并发；会话状态存放在共享 PostgreSQL 中，runtime 副本可以互换并故障切换。

**伸缩与运维（可选，需 Kubernetes）**

- 按 runtime 划分的运行池，默认关闭：暖副本、HPA、空闲缩到 0 与唤醒、会话粘滞、PDB 处理。部署清单在
  `deploy/pi-durable-host`。
- 存量共享镜像模式下，每个 Agent 提交自己的 pnpm lockfile，Weaver 合并它们（不同版本可以共存，
  peer 依赖图冲突直接拒绝），`runtime-operator` 用 BuildKit 打出新的 runtime 镜像并滚动发布。每个 runtime
  都有自己的 Agent 目录。

**工具与业务系统**

- 远程 MCP 挂载：版本声明 MCP 插槽，Deployment 填入具体 server；凭据由宿主解析，server URL 会经过校验。
- Pi code mode 在 VM 中运行模型编写的脚本；凭据不会进入模型上下文。

**供应链**

- Pi 相关包版本钉死，附带来源证明、签名证明、SBOM、可复现构建和准入清单证据（`docs/pi-durable-*`）。
- `@ecochain/weaver-agent-release` 提供 manifest、快照、受信目录和启动环境校验。

**控制台**

- React Web 控制台，中英文界面，覆盖模板、Agent、Deployment、Runtime、Run 和会话。

### 名字的含义

Weaver 把 Agent 和它需要的东西编织在一起：多个 Agent 编进同一个 runtime，Agent 通过 MCP 编进现有业务
系统，通过 invocation key 编进调用方，会话跨 runtime 副本延续。Logo 是两个相互交织的 A。经由控制面的
Agent 互相调用目前还不支持。

## 与同类产品对比

Weaver 是控制面，不是 Agent 开发框架：LangGraph、AgentScope 和各家 Agent SDK 是编写 Agent 逻辑的地方，
它们可以作为 runtime 接在 Weaver 的 adapter 端口之后，而不是 Weaver 的替代品。

定位相同的产品——一个能托管多种 runtime 的 Agent、并把它们接到现有 API 上的控制面——分为两类：云厂商托管
服务和 Kubernetes 原生平台。Weaver 瞄准两者之间的空白：私有部署，且不依赖 Kubernetes。

| | 云上 Agent 平台（AWS Bedrock AgentCore、Microsoft Foundry Agent Service、阿里云 AgentRun、火山引擎 AgentKit） | [kagent](https://github.com/kagent-dev/kagent)（CNCF Sandbox） | [AgentScope Service](https://java.agentscope.io/v2/en/service)（预览版） | **Weaver** |
|---|---|---|---|---|
| 部署方式 | 厂商云 | Kubernetes（CRD） | 私有部署 | **私有部署；Java + PostgreSQL + Node，不需要 Kubernetes** |
| Runtime / 框架 | 多种，官方提供适配 | ADK、Codex、Claude Code；其他框架以自带镜像经 A2A 接入 | AgentScope harness、外部应用、托管 Codex / Claude Code | **目前是 Pi；其他通过 adapter 端口接入** |
| 不可变版本 | 有（各家细节不同） | digest 寻址的 revision，会话钉住版本 | 版本化定义，会话钉住版本 | **digest 寻址，不可变性由数据库强制** |
| 运行前准入 | 平台托管 | 就绪 / 兼容性条件 | 绑定 / 环境校验 | **针对精确制品的准入凭据 + fencing 租约** |
| 持久运行记录与恢复 | 有 | 会话与事件存 PostgreSQL；挂起 / 恢复 | 会话快照与事件日志 | **按游标排序的事件、证据、产物；崩溃恢复** |
| 业务方调用方式 | 每个 Agent 一个 endpoint（厂商 SDK / API） | A2A 网关，按 Agent 名寻址 | Session / Turn API，带权限范围的 key | **普通 REST + invocation key；幂等、可同步等待、SSE** |
| 现有 REST 接口转工具 | 网关把 OpenAPI 转成 MCP | 通过 MCP server / 网关 | MCP | **任意 MCP server；Spring Controller 经 `mcp-controller-starter`** |

### 为什么选 Pi

Pi 是一小组版本钉死的 npm 包（`pi-durable`、`pi-ai`、`chord`、`pi-codemode`），已经提供持久会话、工具
循环、continuation 和带沙箱的 code mode；Weaver 的 runtime host 在此之上补了 MCP 桥接、PostgreSQL 存储和
轮次租约。这样执行侧只有一个 Node 进程，依赖面小、可审计，不需要在控制面之外再运维框架服务、调度器或集群。

### Weaver 落后的地方

目前只交付了一个 runtime adapter；没有容器级沙箱（只有 Pi code mode 的 VM）；可选的 Kubernetes 运行池
只能伸缩单个 runtime，不能跨 runtime 路由；调用方有 SSE，但还没有 webhook；生产级身份与租户也还没做（见
路线图）。如果你已经在用 Kubernetes，并且现在就要多种框架，kagent 更成熟；如果你只用一家云，那家云的
Agent 平台更合适。

## 执行模型

目前交付的执行面是 Pi Runtime。一次 `Run` 经 runtime adapter 派发到钉死的 `pi-durable` host
（`Harness.open`）：host 负责工具循环、continuation、code mode 和最终的结构化结果。Weaver 接收结果，
记录持久的 `RunEvent` / `Evidence` / `Artifact`，然后执行终态回调。

```mermaid
flowchart TD
    caller["外部调用方 / Web 控制台"] -->|"REST /api/v1"| api["Weaver Java API"]
    api -->|"派发"| adapter["厂商无关的 adapter"]
    adapter -->|"启动 · 取消 · 恢复"| base["执行基座"]
    base -->|"pi-durable Harness"| model["模型"]
    api -->|"RunEvent · Evidence · Artifact"| record[("持久记录")]

    subgraph fixed["Weaver（固定合同）"]
        api
        adapter
    end

    subgraph swap["可替换"]
        base
        model
    end
```

控制面与厂商无关，有两个可替换的接缝：

1. **执行基座**：runtime 通过可替换的端口接入（`RuntimeExecutionPort`、`RuntimeAuthorityProvider`、
   `AgentHostGatewayProvider`、`RuntimeAdmissionRouter`）。目前交付的基座是 Pi Runtime；接入其他基座不需要改平台。
2. **模型**：模型由宿主持有，由 runtime host 注入，而不是由 Weaver 注入。当前交付的 host 使用 DeepSeek；
   任何兼容 OpenAI 的 provider 都可以用同样方式绑定。

这张图的交互版本见 [docs/weaver-architecture.html](docs/weaver-architecture.html)（可缩放的独立页面；
源描述在 `docs/weaver-architecture.json`）。

## 对象模型

六层，依次绑定：

```text
Agent   （身份：名称 + 所有者 + 描述，与实现无关）
  └─ Version   （不可变、digest 寻址的交付物：manifest + schema + digest + artifactUri）
       └─ Deployment （绑定到兼容 Runtime 的 Version + 受控配置）
            └─ Run （一次执行；可组成多轮 Conversation）
Runtime  （执行容量：adapter endpoint + 声明的能力 + 健康状态）
Policy   （执行策略：超时 / token 上限）
```

要让一个 Agent 可以运行，需要依次创建 **Runtime → Agent → Version → Deployment**，再对 Deployment 提交
**Run**。**Conversation** 把多个 Run 串起来，后一轮可以记住前几轮的上下文。

## 仓库结构

| 路径 | 用途 |
|------|------|
| `apps/platform-api` | Java 21 / Spring Boot / MyBatis-Plus 控制面与对外 API |
| `apps/platform-web` | React 控制台（中英文） |
| `packages/agent-release` | 标准 Agent 文档、schema 与校验 SDK |
| `packages/runtime-adapter-contracts` | 控制面与 runtime adapter 之间的版本化协议合同 |
| `tools/pi-durable-host-admission` | pi-durable runtime host（准入候选），供冒烟测试和 `scripts/local-dev.mjs` 使用 |
| `tools/agent-evals` | 独立的 Agent 用例回归评测（vitest-evals），通过 Run API 对选定 Deployment 批量跑固定合成用例 |
| `contracts/platform` | JSON schema（OpenAPI 与 platform/runtime-adapter schema） |
| `runtime-operator/` | Go lockfile operator + BuildKit 构建 Job（不在 pnpm workspace 内） |
| `tests/fixtures/pi-durable-runtime` | Pi durable runtime 的测试 fixture |
| `examples/echo-agent` | 最小的、与厂商无关的演示 Agent |
| `examples/spring-controller-mcp` | 可独立构建的 `mcp-controller-starter`，以及 Controller → MCP → Agent 示例 |
| `docs/pi-durable-*` | 版本钉死的 Pi 相关包的供应链与准入证据 |

## 一个最小的演示 Agent

仓库在 [`examples/echo-agent`](examples/echo-agent) 提供了一个与厂商无关的 echo Agent。它演示了不可变、
digest 寻址的 Agent 文档，并通过 `@ecochain/weaver-agent-release` SDK 完成一次往返校验：

```bash
node examples/echo-agent/validate.mjs
```

脚本会规范化文档、计算 digest，并对照运营方的批准记录校验规范化后的文档。它会打印平台用来寻址该不可变
版本的制品 URI（`weaver-agent-data:sha256:…`）。

## 把 Spring Controller 暴露成 MCP 工具

[`examples/spring-controller-mcp`](examples/spring-controller-mcp) 是一个可运行的
Controller → MCP → Weaver Agent 示例。`mcp-controller-starter` 是独立 Maven 模块
（Spring Boot 3.5.3、Spring AI 1.1.8，依赖只来自 Maven Central）。它按
`mcp.controller.include` 暴露接口（默认只有 GET），并用回环 HTTP 调用，因此原过滤器和
鉴权仍然生效。Deployment 用现有的 `mcpServers` 挂上这个服务。

```bash
./mvnw -B -f examples/spring-controller-mcp/pom.xml verify
```

## 对外 API 流程

运营方一次性发布 Agent：

```text
POST /api/v1/runtimes                            注册执行容量
POST /api/v1/agents                              注册 Agent 身份
POST /api/v1/agents/{agentId}/publications       发布不可变版本（声明式）
POST /api/v1/deployments                         把版本绑定到兼容的 runtime
PUT  /api/v1/deployments/{id}/invocation-key     给 Deployment 绑定一个可读的 key（只能绑定一次）
```

之后业务服务像调用普通 HTTP API 一样按 key 调用：

```bash
curl -X POST "http://localhost:18080/api/v1/deployments/by-key/order-summary/runs?waitSeconds=30" \
  -H "Authorization: Bearer $WEAVER_TOKEN" \
  -H "Idempotency-Key: order-42-summary" \
  -H "Content-Type: application/json" \
  -d '{"input": {"orderId": "42"}}'
```

- 用相同的 `Idempotency-Key` 和输入重试，会返回原来的 Run，而不会再启动一次。
- `waitSeconds`（1–30）会在同一个响应里返回已结束的 Run；超时则返回 `202` 和 `runId`，调用方继续轮询。
  不传则立即返回。
- invocation key 只能绑定一次，之后不能改指向。它是地址，不是凭据：调用方仍然需要鉴权，而且调用方的
  token 不会转发给 Agent 的工具。

其他调用侧端点：

```text
POST /api/v1/runs                                按 Deployment ID 提交 Run
GET  /api/v1/runs/{runId}                        轮询直到终态
GET  /api/v1/runs/{runId}/events                 Run 事件流（SSE）
POST /api/v1/runs/{runId}/cancel                 取消 Run
POST /api/v1/conversations                       创建多轮会话
POST /api/v1/conversations/{id}/turns            提交新一轮
GET  /api/v1/conversations/{id}/events           会话事件流（SSE）
```

## 安全与生命周期边界

- Runtime endpoint 和凭据引用只来自运营方受信配置，不来自浏览器、Agent 文档或 Run 输入。
- provider 的 origin 和凭据由 Deployment 的宿主绑定注入；模型和事件文本无法选择或改写 endpoint 与凭据。
- 取消精确作用于 Pi 会话 / 请求，不会关停承载其他 Run 的共享 host。
- `online` 只表示最近一次健康心跳正常，不保证某次 Run 一定成功。
- 密钥不会提交到 Git、`VITE_*`、Agent 文档、Run JSON、截图或日志中。

## 路线图

大致按优先级排序。

1. **生产加固**——从"实验性预览"走向生产：
   - 生产级身份与租户（目前只有 `local` profile 有鉴权；非 `local` profile 拒绝所有请求）；
   - 面向调用方的 webhook（SSE 和游标轮询已经提供）；
   - 密钥管理以及真实的 provider / 租户隔离；
   - Agent 制品的 registry 发布，以及 TTL / TOCTOU 加固；
   - 把 Pi runtime 从钉死的 `pi-durable` 1.3.0 升级到 1.7.x：新版原生支持审批闸门（工具调用可以挂起，等人确认或等 webhook）、按会话限制轮数、成组提交。升级需要一个原生的 PostgreSQL 存储适配器（现有适配器靠翻译 SQLite SQL，覆盖不了新版存储核心）、一次不可回滚的数据迁移，以及重新出具准入证据。

2. **伸缩与运维**：
   - 跨 runtime 路由（按 runtime 划分的 Kubernetes 运行池已经提供：暖副本、空闲缩到 0、会话粘滞，默认关闭）；
   - Deployment revision 滚动升级；
   - 能力组合与模板编辑。

3. **开源**：
   - 把 `mcp-controller-starter` 发布到 Maven Central（模块和 Controller → MCP 示例已经在本仓库，且只使用公开依赖构建）；
   - 更多业务 Agent 示例。

## 许可证

Apache-2.0——见 [LICENSE](LICENSE)。版权与第三方声明见 [NOTICE](NOTICE)。
