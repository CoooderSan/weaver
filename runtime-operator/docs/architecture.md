# 架构

Weaver 执行面依赖交付：**Weaver 出 lock，builder 出镜像，operator 滚动。** 构建不放进 Weaver 仓库。`weaver-runtime-builder` 和 operator 同一仓库，产物是独立的 Job 镜像。

JSON 字段见 [contract.md](contract.md)。契约 SSOT 是 Weaver MR 55。

```mermaid
flowchart LR
  Operator -->|"GET /internal/v1/lockfiles/events"| Weaver
  Weaver -->|"lock.changed"| Operator
  Operator -->|"Job wrt-b-digest"| Builder
  Builder -->|"GET /internal/v1/lockfiles/latest"| Weaver
  Builder -->|"BuildKit push"| Registry
  Builder -->|"POST /internal/v1/lockfiles/builds ready/failed"| Weaver
  Weaver -->|"lock.updated imageRef"| Operator
  Operator -->|"pin imageRef"| Runtime
  Runtime -->|"latest@sha256"| Pods
```

## 组件

| 组件 | 在哪 | 职责 |
|------|------|------|
| Weaver | 本仓库外 | 校验注册、合并 lock、算 `stateDigest`、发 lockfile 事件、提供 latest、收 `/builds`、赋 `lockVersion`。不跑 install。 |
| operator | `operator/` | 选主轮询 events：`lock.changed` 按 digest 幂等起 builder Job，`lock.updated` 把 Runtime Deployment 钉成 `imageRef`。HTTP 用标准库，不上 Gin。 |
| builder | `builder/` | 一次性 Job：拉 latest、frozen install、rootless BuildKit 打镜像、push、向 Weaver `/builds` 回报。跑完退出。 |
| Runtime | 集群里已有 Deployment | 跑 `latest@sha256`。HPA 扩出来的 Pod 拉当前 digest，进来 Ready，不再安装。 |

Operator 读取 latest 核对状态，不保存或转发 lock 正文。Builder 直接从 Weaver 拉取构建输入。

## 流程

1. Agent 注册 → Weaver 校验（exact pin、同 Version 不可变）。只更新当前 lock 状态并算出 `stateDigest`，**不发 lockfile 快照，Weaver 不跑 install**。
2. operator 选主轮询 `GET /internal/v1/lockfiles/events?after=`（Bearer + `X-Weaver-Runtime-Id`）。
3. `lock.changed`：operator 按 `stateDigest` 起 Job `wrt-b-<16 hex>`。重试追加 `-r<buildAttempts>`，同一尝试重放时沿用原 Job；连续注册合成一次构建。
4. builder → Weaver：`GET /internal/v1/lockfiles/latest`，按 `content` frozen install。digest 与 Job 不一致则跳过。
5. builder 用 rootless BuildKit（`buildctl-daemonless.sh`）打运行时镜像：只含运行时 + 依赖，不含 smoke、不含 lockfile。push 到同一个镜像名。
6. builder → Weaver：`POST /internal/v1/lockfiles/builds`，成功 `buildStatus=ready` + `imageRef`，失败 `failed` + `BUILD_FAILED` / `PUSH_FAILED`。**不带 `lockVersion`**。
7. 只有当前摘要成功时，Weaver 赋版本后发 `lock.updated`。Operator 比对版本及摘要后才更新 Deployment，失败不升版本。
8. 迟到成功只保存历史版本，仍待构建的当前目标补发 lock.changed。Operator 在执行前核对 latest，过期事件不触发构建或滚动。
9. 可选[发布前排空](protected-rollout.md)阻止继续接单，已接受任务及未投递结果阻止更新。超时报告 DRAIN_TIMEOUT，更新前保留旧 Pod。原有空闲会话需确认能在新环境恢复。
10. 历史 digest 保留 3 个，无引用再 GC。回滚：重发旧 `lockVersion`（指向已有镜像，不重建）。

`lockVersion` 只由 Weaver 在构建成功后赋。operator 自己的滚动错误是 `ROLL_TIMEOUT` / `DRAIN_TIMEOUT`，不回调成构建失败。

`POST /lock.changed` 返回 410。人工重试使用 [Weaver 重试接口](contract.md#人工重试)。`POST /build-report` 仅对旧 Builder 返回兼容确认。镜像变更由选主轮询控制面事件驱动。

## 已定约束

- 鉴权：operator / builder 用独立 service token + Runtime-Id，不用用户凭据。
- 打包在 builder Job 里做，不把 BuildKit/buildah 引进 operator。不用 kaniko。
- Job 按 rootless BuildKit：uid 1000、`BUILDKITD_FLAGS=--oci-worker-no-process-sandbox`、seccomp/AppArmor Unconfined。集群不允许 Unconfined 则构建起不来。
- 同 digest 幂等；失败 Job 可删了再拉。
- 当前切片假定 Runtime Deployment 已存在（`RUNTIME_DEPLOYMENT`）。无 Deployment 时由 operator 创建，后做。

## 现状

已落地：选主轮询 events（失败退避到 1min；Weaver TRUNCATE 后若当前 max id 小于游标则归零）；`lock.changed` 起 Job；builder 拉 `/internal/v1/lockfiles/latest`、写 Dockerfile、`buildctl` push、`POST /internal/v1/lockfiles/builds`；`lock.updated` 钉镜像。builder 镜像基于 `moby/buildkit:v0.34.2-rootless`。Dockerfile 不拉 docker.io frontend；`corepack pnpm` frozen install（用 `node` 在可写目录安装，最终镜像只替换 `node_modules` 并以 `node` 启动，`dangerouslyAllowAllBuilds`，`minimumReleaseAge=0`）；`NPM_REGISTRY` 给国内源。builder 镜像在部署里钉 digest。

仍未覆盖手工删除和 HPA 缩容时的排空保护。未做：operator 创建 Deployment；独立 CRD；token 改 Secret；BuildKit 跨 Job 缓存（现在是 Job 内 emptyDir）；digest GC；events cursor 持久化（重启从 `after=0` 重放）。基础镜像要有运行时代码和 `package.json`；pnpm 走 corepack，不要求 `/usr/bin/pnpm`。
