# 独立 Agent 制品交付与验收

适用范围为受信 Node 工具扩展、Pi Durable 1.3.0 和 Node 24.20.0。默认关闭。已有声明式发布无需变更。启用后，Agent 工程自行冻结安装并预构建私有依赖。公共 Host 镜像只随平台升级。平台仍负责批准指定版本、记录业务调用和审计。

## 决策与约束

- 发布时在原有声明式文档中可选加入 `codeArtifact`。文档摘要绑定描述，描述中的 `digest` 绑定下载字节，`manifestDigest` 绑定解包后的准确文件清单。`runtimeReleaseDigest` 来自独立配置的基座身份。运行事件中这个值不能证明容器实际镜像 ID，部署验收还应对照 Pod 的 imageID。
- v1 采用按摘要寻址的 JSON 包，最大 128 MiB，适合小型工具。大型制品需另行评估流式协议。格式固定为 `weaver-node-v1`，平台与 Node ABI 精确匹配。输入不接受任意 URL、运行参数或下载凭据。
- 扩展仅导出工具工厂。Host 按 Run 创建 Worker，将工具名与批准范围和 Agent 声明核对。Worker 提供模块生命周期隔离，扩展仍有操作系统权限。只批准已评审的可信代码，禁止将该入口用作不受信代码沙箱。
- 本地缓存始终可重建。共享 PostgreSQL 保存准入投影和会话 Journal。业务工作文件的跨节点持久化需要额外存储。当前只验证两轮之间的切换，执行中断后的原 Run 接管与结果补投另见 #54 和 #55。

## 本地验收

从仓库根目录执行，需要 Java 21、Docker、Node 24.20.0 和 pnpm 9.15.4。使用临时 PostgreSQL、模拟模型和测试 MCP。不要提供线上凭据。

```sh
pnpm install --frozen-lockfile
npm ci --prefix tools/pi-durable-host-admission --omit=dev --ignore-scripts --no-audit --no-fund
for project in packages/agent-release/examples/agent-a packages/agent-release/examples/agent-b; do
  (cd "$project" && pnpm --ignore-workspace install --frozen-lockfile --ignore-scripts)
done
pnpm test:agent-release
pnpm build:platform-api
pnpm smoke:artifact-conversation
WEAVER_SMOKE_CACHE=warm WEAVER_SMOKE_SAMPLES=10 pnpm smoke:agent-release
WEAVER_SMOKE_CACHE=cold WEAVER_SMOKE_SAMPLES=10 pnpm smoke:agent-release
```

预先准备依赖缓存、两个 PostgreSQL 16 镜像（`16` 和 `16-alpine`）及工具链后，可为 npm 和 pnpm 安装命令加 `--offline`。没有缓存时由 CI 先从授权代理补齐。禁止通过放宽锁文件校验或在执行 Pod 内安装来补救。私有 scope 单独指定授权源，构建凭据通过临时挂载提供。

| 验证入口 | 观察点 |
|---|---|
| [SDK](../packages/agent-release/README.md) 与 Host 单元测试 | 开发依赖排除、内容校验、授权轮换、缓存损坏与容量、并发、取消、排空 |
| [换副本](../tools/pi-durable-host-admission/smoke-artifact-conversation.mjs) | 独立 Host 目录、共享数据库、原始会话上下文与工具结果、下载期间取消 |
| [完整联调](../scripts/smoke-agent-release.mjs) | 真 Java 控制面和 PostgreSQL。未批准版本被拒绝。两个版本并发执行，实际工具返回 169 和 158，每个新 Run 只有一次 MCP 调用，重复请求返回相同 Run |
| [引用报告](../apps/platform-api/ops/code-artifact-retention.sql) | 只读查询。RETAIN 需保留，REVIEW_EXTERNAL_PINS 仍需核查审批、检查点和回退窗口。报告不执行删除 |

两个示例使用同名包的不同版本。169 和 158 是示例正则表达式源码的长度，用于证明确实加载了预期版本。样本数为每个部署的调用次数，取值 1 至 30。脚本在两种缓存状态下分别统计。warm 使用已准入的缓存，断言运行时无下载。cold 将本地缓存空闲期限缩到 1 毫秒，每轮前等待过期，断言每次新 Run 均重新下载，运行进程和数据库保持存活。

- firstModelChunkMs 从发出业务请求计到本地模型替身写出第一段工具调用。这个指标不代表用户收到首个答案 Token 的延迟。
- runTimeToResultMs 计到调用方取得最终结果，不含幂等重试。artifactLoadMs 来自执行事件。
- sampledPeakHostRssKiB 是每 100 毫秒用 ps 采样的 Host RSS 最大值。平台不可用时返回 null，短暂的峰值可能未被采到。不要用小样本确定生产性能目标。

## 按部署启用与回退

1. 按 [V45 升级顺序](../runtime-operator/docs/contract.md#v45-共享准入回执升级) 暂停派发和准入 Worker，排空并停止旧 Host，完成控制面迁移后再启动包含 SDK 的新版 [Host 镜像](../tools/pi-durable-host-admission/container/Dockerfile.artifacts)。启动准入 Worker，待重新准入完成且目标版本恢复 READY 后再放流。确认 Service 和粘滞地址都已指向兼容实例。旧 Host 会拒绝含 `agent.codeArtifactDigest` 的新请求。遇到拒绝不可去掉该标记重试。
2. 依照 [SDK 打包命令](../packages/agent-release/README.md#独立扩展制品weaver-node-v1) 生成对象，按原文件名上传外部仓库并核对下载字节。根据 [Host 配置](../tools/pi-durable-host-admission/ARTIFACTS.md) 在所有目标副本配置相同批准清单和基座摘要，使用独占的本地缓存目录。先验证仓库和模型、MCP 的网络策略。
3. 读取最新 catalog，将 CLI 输出放入 `source.definition.codeArtifact`。通过 [发布合同](../contracts/platform/README.md#optional-independent-node-artifacts) 登记新版本。只在目标 Host 真实加载、准入返回 ready 后转移新请求。新增其他制品批准后，可使用原扩展版本新建部署。平台按当前目录重新校验摘要、兼容目标、工具与策略。被撤批的制品不能通过重新部署恢复授权。
4. 在隔离集群中保留旧部署，使用新部署完成两轮会话。第一轮完成后替换 Host Pod，核对新 Pod UID、挂载的空缓存和对象下载次数。第二轮继续使用原 conversationId，核对 deploymentRevisionId、工具结果、首轮上下文和 `agent.artifact.loaded` 摘要。第三轮应命中缓存。另测阻断下载、授权过期、拒绝未批准对象和混合版本派发。使用临时命名空间并在结束后清理。
5. 回退时停止向候选部署引流，选择已经验证的旧部署，复核可用性。旧会话仍指向原 Revision。保持两套制品及批准记录可用，直至所有恢复引用释放。不要先移除在用摘要。自动回退、同一业务地址下的显式版本切换和跨 Harness 会话迁移不在本次交付内。
6. 存量全局 lock 入口继续可用。旧 Operator 的升级顺序及受控重试见 [Operator 合同](../runtime-operator/docs/contract.md)。新 Agent 路径不触发全局合并。旧路径退出需要单独决定。

Host 收到 SIGTERM 会拒绝新工作并在进程预算内等待在途任务。该预算必须小于 Pod 终止宽限。超时会记录 DRAIN_TIMEOUT 并退出。若要求超时保留旧 Pod，调度层必须在 Kubernetes 发出终止信号前完成排空协调。可为 Operator 启用[发布前排空保护](../runtime-operator/docs/protected-rollout.md)。它仅覆盖该 Operator 发起的更新，手工删除、HPA 缩容与节点故障仍需单独处理。

## 可选的 Kubernetes 换 Pod 测试

[测试入口](../tools/pi-durable-host-admission/smoke-kubernetes-turns.mjs) 会重启指定的测试 Host。仅在可丢弃的本地 kind 集群上使用。命令不会安装集群、平台或数据库。测试完毕后删除本次创建的专用集群。

1. 使用专用 kubeconfig，在 `w83` 命名空间启动 PostgreSQL、平台 API（local profile，启用准入和派发）和一个副本的 Host Deployment。固定名称为 `host`，设置 Deployment 元数据标签 `weaver83-disposable=true`。为 Host 配置 `/health` readiness，数据和缓存用 Pod 独占的 emptyDir。控制面回调、Host 注册地址和 Journal 必须可从集群内访问。将 API 端口转发到本地回环地址。
2. 在匹配目标架构的环境中打包两个示例。只给测试替身挂载 `/blobs/<64-hex>.json`，在 Host 同一 Pod 启动 [回环服务](../tools/pi-durable-host-admission/test-support/fixture.mjs)。模型模式设为 `loopback`，模型地址为 `http://127.0.0.1:19291/v1`，制品地址为 `http://127.0.0.1:19291/`。工具列表为 `color_count`。仅使用合成数据。
3. 按清单批准两个摘要，再登记两个版本并各建一个通过准入的 Deployment。为输入 schema 声明必填的字符串字段 `message`。设置下列变量和本地测试身份 `WEAVER_LOCAL_USER_TOKEN`，执行测试。

```sh
node tools/pi-durable-host-admission/smoke-kubernetes-turns.mjs \
  --restart-disposable --kubeconfig "$TEST_KUBECONFIG" --context "$TEST_KIND_CONTEXT" \
  --namespace w83 --api "$TEST_LOOPBACK_API" \
  --a "$DEPLOYMENT_A" --digest-a "$DIGEST_A" \
  --b "$DEPLOYMENT_B" --digest-b "$DIGEST_B"
```

测试先执行两条会话的首轮，替换 Pod 后立即提交第二轮，再在同一新 Pod 上提交第三轮。脚本核验数据和制品缓存都是 emptyDir：第二轮必须再次下载（`cache.misses`），第三轮命中缓存（`cache.hits`）。旧连接可能仍指向排空中的副本。只有明确拒收当前 Run 的响应可以释放派发占用并重试。租约和轮询周期影响等待时间。对不确定的请求，不能凭一次网络错误判断其未执行。

[#81 联调入口、覆盖矩阵和清理步骤](issue-81-verification.md)。


## 其他验收入口

- [保留策略和历史镜像重发](../tools/agent-artifact-ops/README.md)提供外部引用核对和只读盘点。只有显式标记的独占测试镜像目录允许隔离文件。重发由运维先核对镜像并显式选择历史版本，脚本不会代替仓库做永久删除。
- [DSH 验证适配器](../tools/dsh-acceptance/README.md)使用真实 CLI 与本地模型替身验证无工具调用和取消。仅在 local profile 显式启用，尚未声明 Pi 扩展或同等恢复能力。
