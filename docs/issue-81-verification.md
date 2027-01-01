# Issue #81 联调入口

把独立制品（#79 / #49 / #82 / #80）串成一次可重复验收：Invoker 执行、空缓存换副本续聊、公共 Host 排空切流。默认关闭制品。不要对共用命名空间运行 kind 脚本。#54 / #55 的执行中接管不在本页。

## 本地（默认）

从仓库根目录，使用临时 PostgreSQL 和 loopback 模型。不要提供线上凭据。

```sh
pnpm install --frozen-lockfile
pnpm test:agent-release
pnpm smoke:artifact-conversation
WEAVER_SMOKE_SAMPLES=1 pnpm smoke:agent-release
WEAVER_SMOKE_CACHE=cold WEAVER_SMOKE_SAMPLES=1 pnpm smoke:agent-release
cd runtime-operator/operator && go test ./...
```

| 入口 | 覆盖 |
| --- | --- |
| `pnpm test:agent-release` | SDK、缓存损坏、授权轮换、kind 夹具的 emptyDir 断言 |
| `pnpm smoke:artifact-conversation` | 两个独立空缓存目录、共享 Journal、取消、互斥、排空 hold |
| `pnpm smoke:agent-release` | 两个示例工程打包、登记、准入、Invoker `by-id`、同名包多版本、未批准拒绝。发布后 Host `catalogDigest` 与 `runtimeReleaseDigest` 不变 |
| `WEAVER_SMOKE_CACHE=warm\|cold` | 热缓存 `runDownloads=0`，冷缓存每次新 Run 重新下载；打印 firstModelChunkMs / artifactLoadMs 的 p50/p95 和峰值 RSS |
| `go test ./...`（operator） | 预览池未就绪不切流、切流后旧副本 hold、忙碌与 DRAIN_TIMEOUT、迟到构建不改已上线镜像（#78） |

结束后脚本删除临时目录并停掉一次性 Postgres 容器。

## 可丢弃的 kind 集群

[smoke-kubernetes-turns.mjs](../tools/pi-durable-host-admission/smoke-kubernetes-turns.mjs) 会重启名为 `host` 的 Deployment。仅限带 `weaver83-disposable=true` 的一次性集群，命名空间 `w83`。命令不安装平台。

Host 必须把 `WEAVER_DATA_DIR` 和 `WEAVER_ARTIFACT_CACHE_DIR` 挂在 **emptyDir** 上。测试：

1. 两个 Deployment 各跑第一轮（空缓存，`cache.misses >= 1`）。
2. 滚动替换 Pod，UID 必须变化。
3. 原 conversation 第二轮：新 Pod 再次 `cache.misses >= 1`，工具结果与 `agent.artifact.loaded` 摘要与第一轮一致。
4. 同一新 Pod 第三轮：`cache.hits >= 1`。

准备步骤见 [independent-agent-release.md](independent-agent-release.md#可选的-kubernetes-换-pod-测试)。测完删除该 kind 集群。

公共基座滚动不要用这个重启脚本。按 [protected-rollout.md](../runtime-operator/docs/protected-rollout.md) 在隔离命名空间启用预览 lane：新副本 Ready 后再切 Service；未就绪时主池继续接单。

## 明确不覆盖

- 共用 Eco / 生产命名空间
- 公网 npm（制品按摘要从批准仓库取）
- 手工 `kubectl delete pod`、HPA 缩容、节点故障（受保护滚动只管 Operator 发起的更新）
- #40 业务 Revision 显式回退、#54 原 Run 接管、#55 回调补投、#68 第二种 Runtime
