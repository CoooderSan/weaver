# 可选的 Kubernetes

Weaver 不依赖 Kubernetes。笔记本上用 `scripts/local-dev.mjs` 就能跑控制面、PostgreSQL 和一个 Pi
Host。本目录给已经有集群（kubeadm、k3s、kind）并希望起副本池的部署使用。

没有 Weaver CRD。官方可丢弃的 Kubernetes 冒烟使用 kind 1.33.1；产品不钉死 k3s 版本。

[English](README.md)

## 本目录有什么

| 路径 | 作用 |
| --- | --- |
| [`pi-durable-host/`](pi-durable-host/) | Host Deployment、Service、HPA、PDB、NetworkPolicy、冷池 RBAC |
| [`platform-web.yaml`](platform-web.yaml) | 控制台 Deployment 示例 |
| [`../runtime-operator/docs/`](../runtime-operator/docs/) | lockfile Operator、Flyway 说明、可选的发布前排空 |

平台 API、PostgreSQL 和 Operator Deployment 不在本目录写全。请在同一命名空间提供它们，PostgreSQL 16
使用持久卷，Flyway 应用到 API 镜像自带的版本（当前 `main` 到 V46）。

## 声明式路径的最低要求

默认 Host 镜像是 `tools/pi-durable-host-admission/container/Dockerfile`，composition 为
`pi-durable-standard`。独立制品默认关闭。

| 项 | 约束 |
| --- | --- |
| 节点 | 使用 amd64 镜像时节点为 linux/amd64；跨节点续聊至少两台可调度节点 |
| PostgreSQL 16 | 持久卷。API 库和 Host Journal 都在这里。Host `/data` 只用 emptyDir |
| Host 副本 | 两份。HPA `minReplicas` 2，PDB `minAvailable` 1，RollingUpdate `maxUnavailable: 0` |
| 监听 | `WEAVER_BIND_HOST=0.0.0.0` |
| 目录 | `WEAVER_RUNTIME_RELEASE_DIGEST` 必须是 `sha256:` 加 64 位小写十六进制，且与正在运行的 Host 镜像一致。不设则 catalog 没有 composition |
| 密钥 | 平台与 Host token、模型密钥。不要写进清单或 `VITE_*` |
| 探针 | Host `/health` 就绪。`terminationGracePeriodSeconds` 必须大于 Host 排空窗口（示例为 30 秒） |

Host 池的 apply 顺序见 [`pi-durable-host/README.md`](pi-durable-host/README.md)。在已有会话之前保持
`weaver.platform.pool.reclaim.enabled` 关闭；空库会立刻被判定为可排空。

通过 `POST /api/v1/agents/{id}/publications` 发布 Agent。直接 `POST .../versions` 会返回
`409 managed-publication-required`。

## HTTP 控制台

示例 Service 是 ClusterIP。若用纯 HTTP 暴露控制台（NodePort 或 HTTP Ingress），浏览器不是安全上下文，
没有 `crypto.randomUUID`。请使用 HTTPS，或在控制台的 web 服务器注入 polyfill。不要把内网主机名提交到 Git。

## 会话选路

平台把会话粘在第一次接单且仍 Ready 的那台副本上。新会话的下一轮可以落到另一台副本。同一会话跨副本续聊
发生在粘滞目标 NotReady 时。Service 没有 sessionAffinity。

手工 `kubectl delete pod` 和 HPA 缩容不在[发布前排空](../runtime-operator/docs/protected-rollout.md)覆盖范围内。

## 之后再打开

| 能力 | 额外集群件 | 何时 |
| --- | --- | --- |
| 共享镜像锁合并 | `runtime-operator`、builder Job、Job 能推送的镜像仓库 | 仍把各 Agent lockfile 并进同一 Host 镜像时 |
| 独立制品 | `Dockerfile.artifacts`（Node 24.20.0）、每台副本相同的批准清单和缓存、制品库 | 按 [independent-agent-release.md](../docs/independent-agent-release.md) 选择启用。旧探针 Host 会拒绝 `agent.codeArtifactDigest` |
| 空闲缩到 0 | 平台 ServiceAccount `weaver-platform-pool-reclaim`，`pool.kubernetes.enabled=true` | 先跑暖池。reclaim 会删除或重建 PDB |
| Host 受保护滚动 | 额外 RBAC、排空 token、Deployment 与 Service 的 lane 标签 | 仅覆盖 Operator 发起的镜像更新 |
| 执行中接管 / 回调补投 | 共享 Journal 加两台 Host；集群证明是 Run 执行中杀掉真实 Pod | 未交付的 [#54](https://github.com/CoooderSan/weaver/issues/54) 与 [#55](https://github.com/CoooderSan/weaver/issues/55)。协议也可以在本地多进程验证 |

[#54](https://github.com/CoooderSan/weaver/issues/54) 在副本执行中途失败时接管**原 Run**，并拒绝过期写入。
[#55](https://github.com/CoooderSan/weaver/issues/55) 保留原始结果并在回传中断后补投。当前清单不包含这两项。
#54 的验收要求同时记录本地进程和真实 Pod 切换。

## 相关

- 本地 Hello World：`scripts/local-dev.mjs`
- 仅限 kind 的 Host 重启冒烟：`tools/pi-durable-host-admission/smoke-kubernetes-turns.mjs`（可丢弃集群，不要指向共用命名空间）
