# 共享 Runtime 镜像的发布前排空

适用于 Operator 消费 `lock.updated` 更新已有 Deployment 的路径。独立 Agent 制品发布无需滚动公共镜像。默认保留原部署行为。以下步骤会更改指定的集群，请先在隔离环境验证。

## 启用条件

- 配置共享 PostgreSQL Journal。部署使用专用标签选择器、Host TCP 8092、RollingUpdate、maxUnavailable 为整数 0、maxSurge 至少一个副本。启动探针必须能识别错误镜像。更新前要确保所有旧会话的扩展、数据和文件可在新实例上恢复。
- Host 和 Operator 在同一受信命名空间内，保护 Pod 间链路（例如透明 mTLS）。Operator 只访问实际隶属于目标 Deployment 的 Pod IP，不使用代理或重定向。若使用网络策略，先配置 [Host 的基础访问策略](../../deploy/pi-durable-host/networkpolicy.yaml)，再叠加本目录的可选策略。仅应用排空规则会让未配置其他允许规则的 Host 拒绝控制面。
- 由部署方在同一命名空间预置 Secret `weaver-runtime-drain`，只含一个名为 `RUNTIME_DRAIN_TOKEN` 的独立随机值。不要复用平台 API 或 Host 回调凭据，也不要将排空凭据传给 Builder。每组 Runtime 使用独立凭据。
- 启用保护前先完成支持排空协议的 Host 和 Operator 首次升级，旧 Host 不支持该协议。以下配置命令自身也会触发滚动，需在维护窗口操作。

```sh
kubectl -n weaver apply -f runtime-operator/deploy/protected-rollout.yaml
kubectl -n weaver set env deployment/pi-durable-host --from=secret/weaver-runtime-drain
kubectl -n weaver rollout status deployment/pi-durable-host
kubectl -n weaver set env deployment/weaver-runtime-operator --from=secret/weaver-runtime-drain
kubectl -n weaver set env deployment/weaver-runtime-operator RUNTIME_DRAIN_ENABLED=true RUNTIME_DRAIN_TIMEOUT=30m
kubectl -n weaver rollout status deployment/weaver-runtime-operator
```

## 行为和验收

1. 选主的 Operator 确认目标镜像变化后，按 Pod UID 和重启计数核对整个运行池。不可用、归属不清和正在替换中的 Pod 都阻止更新。
2. 向各 Host 发送 `POST /runtime/v1/rollout-drain`，携带独立 Bearer 与 JSON 字段 runtimeId、owner（本次随机 UUID）、action（hold 或 release）。Host 用 60 秒租约锁住接单权。其他 owner 无权解除锁，持有方每轮续租。进程健康检查、取消及回调继续工作。排空期间新提交得到 503，确认未接单时附带原 Run 标识。新任务可能排队，排空时间计入用户等待。
3. 在途 Run、未完成准入和未交付结果均阻止更新。没有活跃执行的可恢复会话不占用原 Pod。全部空闲后重新检查 Pod 集合和最新摘要、版本，通过原始 Deployment 的 resourceVersion 乐观更新。变更前超时报告 DRAIN_TIMEOUT 并解锁，Deployment 镜像不变，轮询失败重试。
4. 更新后续租仍在运行的旧 Pod，等待新副本可用。超时或监视中断报告 ROLL_TIMEOUT，尝试解锁存活旧副本。两个阶段各用一次 RUNTIME_DRAIN_TIMEOUT，默认各 30 分钟。失败不改变构建历史，不自动回滚镜像。已写入的 Deployment 由 Kubernetes 继续调谐，需检查实际副本状态。
5. 回归入口为 `cd runtime-operator/operator && go test ./...` 和根目录的 `pnpm smoke:artifact-conversation`。分别核对忙碌超时、目标漂移、回执缺失、成员变化、空闲放行、租约冲突、取消及跨副本续聊。

## 限制

保护只覆盖本 Operator 主动发起更新前的排空。Kubernetes 不提供与 Weaver 请求原子提交的跨系统事务。人工修改、HPA 缩容、节点驱逐、失去领导权、长时间网络中断和已提交后的替换仍需额外运维保护。进程重启会丢失原租约。失去续租 60 秒后旧副本自动解锁，避免无法恢复服务。目标状态无变化的事件重放不会重新触发更新。不得将这种预检当作运行中断后的接管保障。
