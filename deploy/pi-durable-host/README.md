# pi-durable host deployment shape

The host runs as an interchangeable Deployment pool: the durable journal lives in shared
PostgreSQL (`WEAVER_STORAGE_URL`), turns take a lease per `conversationId`, and `/data` is
**emptyDir** for workspace/spill only. The platform reaches the pool over the Service
(and may sticky to a pod IP after the first accepted turn).

> Historical note: older docs described single-writer + Recreate + RWO PVC. That shape is
> retired for tip; do not reintroduce RWO for lineage.

## What must hold

| Invariant | Where it is enforced |
|---|---|
| Non-root, read-only root filesystem, no capabilities, no privilege escalation | `deployment.yaml` securityContext |
| Shared journal; replicas interchangeable | `WEAVER_STORAGE_URL` + turn lease |
| Only the platform may call it | bearer token from a Secret + `NetworkPolicy` |
| Secrets never in manifests | `secretRef` values are referenced, never inlined |
| Readiness reflects the runtime, not the process | `/health` readiness probe with 503 while draining |
| Host lineage survives scale→0 | platform/PG projection (`/internal/v1/runtimes/{id}/host-lineage`) + host hydrate |

## Q4 pool scale + idle TTL（控制面）

| Mode | Behaviour |
|---|---|
| Warm pool | demo：**HPA min=2 / warm_replicas=2**；正常业务不 scale→0 |
| Drain | Leader lease：**自动**松/删 PDB → 压或删 HPA（拒 `min=0` 则 **delete HPA**）→ scale→0 → cold；清 sticky |
| Wake | 再调 conversationId：清 sticky → scale→N → wait Ready → resume/rebuild HPA+PDB → hot |
| Live protection | 有非终态 Run：**不**进 drain（I6 / `hasLiveRuns`） |
| Sticky | App 层按 conversationId 粘副本；NotReady 允许改挂；cold/wake 清旧 endpoint；**不做**跨副本 rebalance |
| Platform SA | RoleBinding 绑 `weaver-platform-pool-reclaim`；**平台 Deployment 必须** `serviceAccountName: weaver-platform-pool-reclaim`（验收门；见 ops 备注） |

Apply order for acceptance ns:

1. `kubectl apply -f rbac-pool-reclaim.yaml`（平台 SA；目标 ns）
2. **钉死平台 Deployment `serviceAccountName: weaver-platform-pool-reclaim`**（本目录无平台 Deployment 示例）
3. Secret / ConfigMap（含 `platformUrl`、`storageUrl`、`runtimeId`、tokens）
4. `deployment.yaml` `service.yaml` `hpa.yaml` `pdb.yaml` `networkpolicy.yaml`
5. 平台登记 `runtime_pool_workload` 行（namespace / deployment / hpa / warm_replicas=2 / idle_ttl）
6. 打开 `weaver.platform.pool.reclaim.enabled=true` 与 `weaver.platform.pool.kubernetes.enabled=true`

PDB-AUTO：控制面 drain/wake 自动处理 PDB；正常验收**无需**人工 `kubectl delete pdb`。

Only the `pi-durable-host` workload is in scope for this deploy.

## Required environment

| Variable | Meaning |
|---|---|
| `WEAVER_PLATFORM_TOKEN` | bearer the platform presents; also the token the host uses for callbacks / lineage |
| `WEAVER_PLATFORM_URL` | platform base URL for heartbeat + lineage hydrate |
| `WEAVER_RUNTIME_ID` | the runtime registration this pod serves |
| `WEAVER_DATA_DIR` | emptyDir mount (`/data`) |
| `WEAVER_STORAGE_URL` | shared PG journal |
| `WEAVER_POD_IP` / `WEAVER_POD_NAME` | downward API for sticky endpoint |
| `WEAVER_HOST_LINEAGE_ID` | optional seed; otherwise host registers with platform |
| `WEAVER_BIND_HOST` | `0.0.0.0` in a cluster; the default stays `127.0.0.1` |
| `WEAVER_MODEL_MODE` | `real` in production; `faux`/`loopback` only for tests |
| `WEAVER_MCP_SEND_RUN_ID` | `id=url` pairs (or JSON `[{id,url}]`) that may receive `X-Weaver-Run-Id` on `tools/call`. Bare id is ignored. Empty/unset = send to none. Eval recorder must bind id to its exact URL. Recovery uses the same value. |
| `DEEPSEEK_API_KEY` | model credential, from a Secret |

## Rollout

1. Build the image from `tools/pi-durable-host-admission/container/Dockerfile`.
2. Create the Secret / ConfigMap out of band.
3. `kubectl apply -f rbac-pool-reclaim.yaml -f deployment.yaml -f service.yaml -f hpa.yaml -f pdb.yaml -f networkpolicy.yaml`.
4. Point the platform's runtime registration at the Service and admit the runtime.

Draining: `SIGTERM` flips `/health` to `draining`, rejects new Runs and lets in-flight callbacks
finish. `terminationGracePeriodSeconds` must exceed the host's two-second drain window.
