# Weaver 契约

SSOT：Weaver MR 55 / Intent v3.1。整体架构见 [architecture.md](architecture.md)。

鉴权：`Authorization: Bearer <runtimeCredential>` + `X-Weaver-Runtime-Id: <runtime uuid>`。
lockfile 走控制面 HTTP，不走 ConfigMap、不走 git。

前缀：`/internal/v1/lockfiles`。

## GET /internal/v1/lockfiles/events?after=

operator 轮询。`after` 是上一批最后一条的 `id`，首次 `0`。`items` 按 id 升序。

| event | 何时 | operator |
|-------|------|----------|
| `lock.changed` | 新 `stateDigest`，`lockVersion` 为 null | 按 digest 起 builder Job |
| `lock.updated` | Weaver 已赋 `lockVersion`，带 `imageRef` | 把 Runtime 钉成 `imageRef` |

```json
{
  "items": [
    {
      "id": 12,
      "event": "lock.changed",
      "stateDigest": "sha256:<64 hex>",
      "lockVersion": null,
      "imageRef": null,
      "at": "<RFC3339>"
    }
  ]
}
```

Operator 对每页有效事件读取一次 latest，只为当前待构建摘要创建 Job。重试 Job 按 buildAttempts 增加后缀，避免原 Job 仍在退出时吞掉重试。在第三次失败后停止自动重试。重启从头读取，只有 ready 且与当前摘要及版本同时匹配的 lock.updated 可以修改 Deployment。

Operator 保留 `POST /lock.changed` 作手工触发。旧 Builder 发来的 `POST /build-report` 仅确认接收并返回 `rolled=false`，不会修改 Deployment。升级时先更新 Operator，避免旧 Builder 绕过控制面。

## GET /internal/v1/lockfiles/latest

builder 拉当前 lock 全文。`content` / `stateDigest` 永远是当前并集。

`lockVersion`：当前 digest 尚未 ready 则为 `null`。lastReadyLockVersion 指最近一次作为当前目标构建成功的版本，尚未有成功目标时为空。该字段不能证明集群已经上线。

```json
{
  "stateDigest": "sha256:<64 hex>",
  "content": "<pnpm-lock.yaml 全文>",
  "status": "pending",
  "lockVersion": null,
  "lastReadyLockVersion": 3,
  "lastFailureCode": null
}
```

`status`：`pending` | `building` | `ready` | `failed`。

## POST /internal/v1/lockfiles/builds

builder 回报。**不要带 `lockVersion`**，版本由 Weaver 的 `lock_version_seq` 赋。

成功：

```json
{
  "stateDigest": "sha256:<64 hex>",
  "buildStatus": "ready",
  "imageRef": "registry.example/weaver-runtime@sha256:<digest>"
}
```

失败：

```json
{
  "stateDigest": "sha256:<64 hex>",
  "buildStatus": "failed",
  "failureCode": "BUILD_FAILED"
}
```

`failureCode`：`BUILD_FAILED`（frozen install 或打镜像失败）| `PUSH_FAILED`（镜像打出但 push 失败）。

`ROLL_TIMEOUT` / `DRAIN_TIMEOUT` 是 operator 滚动错误，不进 `/builds`。

Builder 开工前遇到过期、已 ready 或重试耗尽的摘要会跳过安装。构建过程中若目标发生变化，旧任务仍向 Weaver 回报。迟到成功只记录可查的历史 lockVersion，不发 lock.updated，不推进 lastReadyLockVersion。新目标仍处于 pending 时补发一次 lock.changed。新目标已 ready 或 failed 时保留其状态和重试次数。

## 运行时镜像

- 仓库一个镜像名，当前目标 `latest@sha256:<digest>`。
- 内容：运行时 + 依赖。不含 smoke、不含 lockfile。
- 历史 digest 保留 3 个，无引用再 GC。
- 回滚：重发旧 `lockVersion`（由其 digest 再指向已有镜像，不重建）。

## 未回报的 Job

先升级控制面，再升级 Operator 和 Builder。新 Job 的环境变量 `WEAVER_BUILD_ATTEMPT` 取创建时的 buildAttempts（0、1、2）。失败回报可带同值的 `expectedAttempts`。控制面持有 lock 互斥锁时检查当前摘要和计数，旧尝试的重复失败不会消耗下一次预算。保留旧客户端省略该字段的格式，但旧客户端不能提供相同的去重保证。

每个 Job 的 activeDeadlineSeconds 为 3600。Leader 在空闲轮询中检查当前 Job，完成或消失且控制面仍无结果时补报一次带计数的 BUILD_FAILED。重新选主会从事件重建观察状态。先保存结果再丢失 HTTP 确认时，以控制面为准。若 Job 和 Operator 同时消失且无回报，重放可按同一尝试名重建 Job。切换到已构建过的目标时复用其历史版本，无需重复发号。
