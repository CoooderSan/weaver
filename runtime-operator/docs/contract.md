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

operator 仍保留 `POST /lock.changed` 作手工触发，Weaver 不会打这条。

## GET /internal/v1/lockfiles/latest

builder 拉当前 lock 全文。`content` / `stateDigest` 永远是当前并集。

`lockVersion`：当前 digest 尚未 ready 则为 `null`。线上可用版本看 `lastReadyLockVersion`，不要把 0 当“还没制品”。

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

回传时若当前 latest 的 `stateDigest` 与本次 Job 不同，跳过回报；operator 下一轮 `lock.changed` 再补。

## 运行时镜像

- 仓库一个镜像名，当前目标 `latest@sha256:<digest>`。
- 内容：运行时 + 依赖。不含 smoke、不含 lockfile。
- 历史 digest 保留 3 个，无引用再 GC。
- 回滚：重发旧 `lockVersion`（由其 digest 再指向已有镜像，不重建）。
