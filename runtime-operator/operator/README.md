# operator

对齐 jobpilot：controller-runtime Manager（选主、healthz）。选主轮询 Weaver `GET /internal/v1/lockfiles/events`。HTTP 用标准库，不上 Gin。整体见 [docs/architecture.md](../docs/architecture.md)。

| 方法 | 路径 | 作用 |
|------|------|------|
| GET | `/healthz` | 探活（进程）；集群探针走 Manager `:8081` |
| POST | `/lock.changed` | 返回 410。人工重试见 [Weaver 重试接口](../docs/contract.md#人工重试) |
| POST | `/build-report` | 旧 Builder 兼容确认，始终返回 rolled=false，不修改镜像 |

builder Job 按 rootless BuildKit 起：uid 1000、`BUILDKITD_FLAGS=--oci-worker-no-process-sandbox`、seccomp/AppArmor Unconfined。内置当前 Job 失败追踪。使用共享 Journal 时可启用[发布前排空](../docs/protected-rollout.md)。

```bash
cd operator
go test ./...
NAMESPACE=weaver RUNTIME_DEPLOYMENT=weaver-runtime \
  RUNTIME_IMAGE=registry.example/weaver-runtime \
  RUNTIME_BASE_IMAGE=registry.example/weaver-runtime-base:dev \
  BUILDER_IMAGE=registry.example/weaver-runtime-builder:dev \
  WEAVER_BASE_URL=http://weaver.example WEAVER_TOKEN=secret \
  WEAVER_RUNTIME_ID=00000000-0000-0000-0000-000000000001 \
  OPERATOR_URL=http://weaver-runtime-operator.weaver.svc:8080 \
  go run ./cmd/operator
```
