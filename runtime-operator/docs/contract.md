# Weaver 契约

SSOT：Weaver MR 55 / Intent v3.1。整体架构见 [architecture.md](architecture.md)。

鉴权：`Authorization: Bearer <runtimeCredential>` + `X-Weaver-Runtime-Id: <runtime uuid>`。
lockfile 走控制面 HTTP，不走 ConfigMap、不走 git。

前缀：`/internal/v1/lockfiles`。

## GET /internal/v1/lockfiles/events?after=

operator 轮询。`after` 是上一批最后一条的 `id`，首次 `0`。`items` 按 id 升序。

| event | 何时 | operator |
|-------|------|----------|
| `lock.changed` | 待构建的 `stateDigest`，`lockVersion` 为 null | 按 digest 和尝试次数起 builder Job |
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

Operator 的旧入口 `POST /lock.changed` 返回 410，不创建 Job。旧 Builder 发来的 `POST /build-report` 仅确认接收并返回 `rolled=false`，不会修改 Deployment。升级时遵循下方顺序，避免旧 Builder 绕过控制面。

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

## 人工重试

1. 使用 Runtime 凭据读取 Weaver 的 `GET /internal/v1/lockfiles/latest`。仅当 `status=failed` 且 `buildAttempts >= 3` 时可人工重试。
2. 同样使用 Runtime 凭据向 Weaver 的 `POST /internal/v1/lockfiles/retry` 提交 JSON。将 `stateDigest` 和 `buildAttempts` 的读数分别填入 `stateDigest` 和 `expectedAttempts`。后者最大为 2147483646。
3. 返回 202 表示已排队。以返回的 latest 为准核对再生成的摘要和内容。跟踪同摘要的 Job 和 latest 确认结果。状态、摘要或次数已变时返回 409，重复请求不会再排队。输入非法时返回 400。
4. Weaver 从已登记贡献重新合并 YAML，保留失败次数并写入 pending 和一条 lock.changed。若再失败，次数加一并停在 failed，需用新读数再次授权。每次授权仅运行一次。

## 存量升级与 V43 修复

1. 暂停新注册和人工重发，等待在途 Builder 交付结果，停止旧 Operator 轮询，并确认旧控制面实例不再接收写请求。不要让旧版回报处理逻辑在迁移提交后继续改写当前指针。
2. 升级控制面并执行 Flyway V43、V44。V44 为同摘要修复后的 YAML 增加独立存储，保留不可变原始快照，迟到成功也能记录修复后的内容。V43 修复当前指针。迁移使用与注册、回报、手动重发相同的事务锁。若当前状态为 pending 且其 stateDigest 已有成功版本，按**摘要**恢复 ready、内容及 lastReadyLockVersion，清除失败计数和失败码，在同一事务中追加一条对应镜像的 lock.updated。不会按最大版本号选择镜像，也不新建版本。无匹配版本、空库和已有 ready 保持原状。
3. 核对 latest 与事件游标，确认目标镜像仍可拉取，先启动新版 Operator，再启用新版 Builder 与写流量。旧 Operator 会忽略新版本校验，不能让它消费修复事件。观察到 lock.updated 只表示发布目标已修复，仍需核对 Deployment 的就绪状态。

## 未回报的 Job

新 Job 的环境变量 `WEAVER_BUILD_ATTEMPT` 取创建时的 buildAttempts（自动尝试为 0、1、2，人工尝试从 3 开始）。失败回报可带同值的 `expectedAttempts`。控制面持有 lock 互斥锁时检查当前摘要和计数，旧尝试的重复失败不会消耗下一次预算。旧客户端省略该字段的失败回报仅在自动尝试期间有效，没有相同的去重保证。

每个 Job 的 activeDeadlineSeconds 为 3600。Leader 在空闲轮询中检查当前 Job，完成或消失且控制面仍无结果时补报一次带计数的 BUILD_FAILED。重新选主会从事件重建观察状态。先保存结果再丢失 HTTP 确认时，以控制面为准。若 Job 和 Operator 同时消失且无回报，重放可按同一尝试名重建 Job。切换到已构建过的目标时复用其历史版本，无需重复发号。

## V45 共享准入回执升级

升级前暂停派发和准入 Worker，等待在途请求完成，停止旧 Host。先完成控制面迁移，再启动新版 Host 和准入 Worker。V45 将缺少平台共享回执的 READY Pi 修订版改为 PENDING，并递增任务令牌。已有共享回执的修订版保持原状态。Worker 使用冻结的准入请求核对当前运行时身份和策略，缺少回执时重新执行准入。确认目标版本恢复 READY 后再恢复派发。若版本进入 UNKNOWN 或 REJECTED，检查运行时身份、制品审批和平台连接后重试准入。

保护发布期间，主 Deployment 的 `weaver-runtime.github.io/primary-seal` 标签记录预览池 UID 和主池代次。换主清理过期预览时，控制器通过 resourceVersion 条件更新进入恢复阶段，阻止旧镜像更新迟到。原副本解封且验活成功后才能回切。不要手工清除此标签。

## V46 派发与回调恢复

升级前暂停派发、排空旧进程，先迁移控制面，再启用新 Worker 和 Host。领取 Run 时记录未发送凭据，创建派发权限时同一事务消耗凭据。历史缺失记录无法证明未发送，仍按不确定结果核对，禁止批量重放。

共享 Host 需要在 Journal 数据库建表和读写权限。weaver_run_callbacks 按 Runtime 和 Run 保存事件、终态与确认标记，重试时复用原始内容。该表包含回调业务数据，应与 Journal 使用相同访问限制和备份策略。仅在平台不能再重发该 Run 且不再需要恢复时，才可清除关联记录。旧版本仅在本地保存的完成记录无法自动跨卷恢复。
