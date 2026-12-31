# 共享 Runtime 镜像的发布前排空

适用于 Operator 消费 `lock.updated` 更新已有 Deployment 的路径。独立 Agent 制品发布无需滚动公共镜像。默认保留原部署行为。以下步骤会更改指定的集群，请先在隔离环境验证。

## 启用条件

- 迁移前暂停派发并等待在途请求结束。补丁移除 `WEAVER_POD_IP`，确认主池及预览池均不再返回 `replicaEndpoint`、平台默认地址为 Service 后，按已核实的会话和旧 Pod 地址逐条执行[旧映射清理脚本](../deploy/clear-protected-sticky.sql)，核对返回的会话 ID 后再恢复派发。脚本不自动运行；不得清除 UNKNOWN 或重派结果未明的请求。
- 换主首次轮询及后续空闲轮询都会核对 Service 和预览池，无需等待新镜像就绪。主池稳定且身份检查通过后回切，确认主池实际承接流量后再排空预览池。
- 仅在独立、受信的 Runtime 命名空间启用。需要临时容纳一整组预览副本和主 Deployment 的 maxSurge。Operator 需要创建 Deployment 和切换 Service，权限见 [可选 RBAC](../deploy/protected-rollout.yaml)。使用非默认名称时同步修改 Role 的 resourceNames。授权创建 Deployment 的主体能指定 Pod 工作负载，请勿将无关服务或敏感凭据放在该命名空间。
- 同名 Deployment 和 Service 必须使用一致的 matchLabels，包含独占的应用标签和 `weaver-runtime.github.io/lane: primary`。禁用 publishNotReadyAddresses。确保平台经此 Service 提交新工作，停用粘滞直连和其他绕开 Service 的路由，并在 GitOps 中排除对 Service 的 lane 字段的持续回写。首次安装时对两个资源使用 [Kustomize 补丁](../deploy/protected-lanes.patch.yaml)。已有 Deployment 的 selector 不可更改，应先在独立命名空间按新选择器并行部署，验证并显式迁移流量，保留旧部署直到安全排空。不得直接删除在用 Deployment 来修改 selector。默认未启用保护的路径不需要该标签。
- 在 ConfigMap `pi-durable-host` 中提供 `runtimeReleaseDigest`，格式为 `sha256:` 加 64 位小写十六进制，取当前部署回执使用的 Runtime Release 摘要。锁文件的状态摘要和镜像摘要各有用途，不得代填。保护模式只支持同一个兼容目标内更新依赖。变更 Runtime Release、Harness 版本、Node 版本、ABI、平台、composition 或代码制品审批集合时，应先独立迁移并重新验证已有部署。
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

1. 接入平台的 Host 在监听前获取平台确认的 lineage。仅当平台明确返回 404 时才提交本地种子或新 UUID，以登记响应的权威值为准。超时、临时故障、响应缺字段时持续退避重试，旧缓存也要重新确认。未接平台的单机可保留本地 lineage，不能开启保护发布。Operator 先逐个核对主池 Host 的身份，在临时 Deployment 注解 `weaver-runtime.github.io/preview-identity` 固定兼容信息的摘要，重启后沿用。随后创建同规格、同基座配置的临时 Deployment `<name>-preview`，它使用目标镜像和独立的 `lane: preview`。Service 仍指向 primary。若新镜像未就绪、Journal 不可达或没有接单能力，主副本不暂停。零副本池无需创建预览。
2. Operator 逐个请求 Host 的 `POST /runtime/v1/rollout-drain`。专用 Bearer、runtimeId、UUID owner 和 action 必填。status 要求 accepting=true。逐个验证主池、预览池的 hostStateLineageId、runtimeReleaseDigest、compositionId、涵盖工具、必选工具和策略的 compositionDigest、approvalDigest 与 codeArtifactTarget 的格式、Harness 及其版本、Node 版本、ABI 和平台。任一副本缺字段或偏离固定摘要时不切流。回切前对更新后的主池做相同检查。再次核对目标摘要和版本后，把 Service 指向 preview，等待该 Service 的 EndpointSlice 至少有一个可用地址且所有可用地址均属于已确认的预览副本。之后才对旧副本执行 hold。粘滞地址和既有连接仍可能得到明确拒收的 503，调用方按原 Run 重试。
3. hold 租约 60 秒。旧 Host 继续完成已接单的执行、准入和回调。Operator 校验预览仍能服务，所有旧副本空闲后复核 Pod UID、容器重启计数及发布目标，通过 resourceVersion 更新原 Deployment。变更前超时报告 DRAIN_TIMEOUT，释放旧副本并在确认可接单时切回 primary。
4. 原 Deployment 的新副本就绪后，先切回 primary，确认 EndpointSlice 已收敛，再排空 preview。使用预览 UID 标记 retiring 并逐副本封存后才发送删除请求。删除响应丢失时核对 UID 和删除时间，未确认则保持封存并重试清理。每阶段采用 RUNTIME_DRAIN_TIMEOUT（默认 30 分钟）。预览接过流量后不得直接删除，若排空超时或主池尚未恢复，保留预览等待重试。重启后依据主 Deployment UID、预览标记和当前 Service 重新核对。禁止手动接管预览或把它作为 HPA 目标。Host 启动时可能恢复任务并上报心跳，即使尚未切流，也只会自动丢弃没有 Pod 的预览。若拉取镜像失败等故障导致预览 Pod 长期无法应答，需排查 Pod 事件，恢复就绪后重试。确需人工清理时，先确认流量已回到健康主池且预览没有在途任务。
5. 在 `tools/pi-durable-host-admission` 执行 `node smoke-lineage-shared.mjs` 验证平台故障恢复和陈旧本地投影纠正。其余验收命令为 `cd runtime-operator/operator && go test ./...` 和仓库根的 `pnpm smoke:artifact-conversation`，分别覆盖未就绪、切流、忙碌、目标漂移、缺失回执、成员变化、租约冲突及冷恢复。恢复前还应检查 Service 当前 lane 与 EndpointSlice，停用功能前必须确保流量已返回 primary 并正常清退临时副本。

## 限制

仅覆盖 Operator 发起的发布。Kubernetes 与 Weaver 不共享事务。网络传播延迟、人工变更、HPA、驱逐、失去领导权和进程重启仍需独立保护。普通 hold 在 60 秒后失效，已封存的 Host 不因超时解锁。已提交的 Deployment 更新会继续执行，本机制不自动回滚镜像，也不替代在途 Run 恢复。
