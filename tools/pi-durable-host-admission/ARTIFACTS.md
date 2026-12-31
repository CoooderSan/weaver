# Pi Host 独立制品

本文适用于受信 CI 构建、经运维批准的 Node 工具扩展。每次准入和每个 Run 都在新的 Worker 中加载扩展，结束时终止 Worker 并释放缓存引用。Worker 隔离模块和生命周期，仍享有宿主进程的操作系统权限。不要接纳不受信的代码。现有声明式 Agent 无需启用此功能。

## 预览制品升级

`weaver-node-v1` 的清单现在将 `compatibility.harnessVersion` 纳入摘要。用新版 SDK 重新打包缺少该字段的预览制品，审批新摘要，再发布引用新摘要的 Agent 版本。先在新副本验证冷启动和缓存命中，保留旧副本直至旧工作结束。仅修改外层描述符无法升级制品。纯声明式 Agent 无需重新打包。

## 准备与验证

从仓库根目录执行。固定 Node 24.20.0、pnpm 9.15.4。构建和执行端须匹配 OS、架构、Node 版本、模块 ABI、Pi 版本与 composition。Linux 发布制品应在对应的 Linux 环境构建。

```sh
pnpm install --frozen-lockfile
pnpm --dir packages/agent-release build
pnpm --dir packages/agent-release/examples/agent-a install --ignore-workspace --frozen-lockfile --ignore-scripts
pnpm --dir packages/agent-release/examples/agent-b install --ignore-workspace --frozen-lockfile --ignore-scripts
npm ci --prefix tools/pi-durable-host-admission --omit=dev --ignore-scripts --no-fund --no-audit
node --test tools/pi-durable-host-admission/test-code-artifact.mjs
node tools/pi-durable-host-admission/smoke-artifact-conversation.mjs --docker
```

最后一条使用私有临时 PostgreSQL 16 容器，要求 Docker 和 postgres:16-alpine 镜像。也可去掉 `--docker` 并显式设置 `WEAVER_TEST_PG_URL` 指向**仅供本次测试**的本地测试库，要求可创建数据库。脚本只删除本次成功创建的随机数据库。进程被强制中断时请单独核对残留资源。

脚本用多个本地 Pi Host 进程，各有独立空目录。A 完成准入和首轮，B 读取模拟平台保存的准入回执，从本地 HTTP 制品库重新取得同一摘要，执行第二轮。核对真实 Pi Journal 中首轮输入、两轮 color_count 返回的 ANSI 包特征和加载摘要。C 在下载被阻塞时取消，验证无后续推理。模型响应、平台回调和制品服务使用本地替身。脚本还并发运行两个独立版本，核对不同依赖的工具结果和上下文隔离，并在新进程中重放已完成的 Run，检查模型调用次数。执行中的原 Run 接管和真实 Kubernetes 调度另行验收。

## Host 配置

构建包含 SDK 的专用镜像时，先完成上面的 SDK 编译，再在仓库根目录执行：

```sh
docker build -f tools/pi-durable-host-admission/container/Dockerfile.artifacts -t pi-host-artifacts:local .
```

需要 npm 代理时可通过 BuildKit 的 `--secret id=npmrc,src=/path/to/build.npmrc` 传入。使用隔离构建目录，排除凭据及测试状态。SDK 运行时路径为 /packages/agent-release/lib。原探针镜像不包含此目录。

| 配置 | 作用 |
|---|---|
| WEAVER_ARTIFACT_BASE_URL | 以 / 结尾的 HTTPS 地址，测试允许回环 HTTP。按制品摘要的 64 位小写十六进制值加 .json 取件，拒绝重定向 |
| WEAVER_ARTIFACT_APPROVALS | 运维维护的批准文件路径，每行一个 sha256 摘要，上限 128 个。轮换时保留仍有会话引用的版本。变更后需使用新 catalogDigest 做后续发布 |
| WEAVER_ARTIFACT_TOKEN_FILE | 可选的只读凭据文件。遇到 401/403 时重读文件再试一次，凭据刷新由外部挂载方负责 |
| WEAVER_ARTIFACT_CACHE_DIR | 仅供单个 Host 进程独占的可写缓存根目录，不能与其他进程或工作区共用。镜像默认 /data/code-cache |
| WEAVER_ARTIFACT_CACHE_BYTES | 已发布快照的字节上限，默认 512 MiB。每进程串行冷安装，缓存根目录同时容纳临时解包和待发布快照。默认独立卷 1 GiB，调大缓存时至少额外预留 256 MiB。单个传输对象上限 128 MiB |
| WEAVER_ARTIFACT_IDLE_MS | 默认 24 小时，在申请引用时按空闲时间清理。容量不足时优先移除最久未使用且无引用的快照 |
| WEAVER_RUNTIME_RELEASE_DIGEST | 实际运行的已批准基座摘要，启用批准文件时必须配置 |
| WEAVER_COMPOSITION_ID / WEAVER_COMPOSITION_TOOLS | 与制品匹配的组合标识、以逗号分隔的允许工具名。示例用 fixture/v1 和 color_count |
| WEAVER_HOST_DRAIN_MS | SIGTERM 后等待在途执行和准入结束的进程退出预算，默认 25000，至少 2000。Pod 终止宽限应大于此值 |

先通过审批文件授权摘要，再读取 catalog 并登记。平台在 codeArtifact 文档内冻结下载对象与清单摘要。Host 在准入时实际加载扩展，回执增加 codeArtifactDigest。派发在 agent.documentCanonical 旁提供相同的 agent.codeArtifactDigest，避免旧副本静默忽略扩展。扩展仅允许导出工具工厂，工具名须同时出现在组合与 Agent 文档；不允许覆盖 codemode 或 mcp__ 前缀。执行记录 agent.artifact.loaded 事件包含实际制品和运行基座标识、加载毫秒数及缓存统计。

本地缓存与远程制品保留独立。缓存丢失不改变发布绑定。隔离工作区文件、保证数据库持久化和保留历史依赖仍由部署方负责。计划滚动时应先在调度层保护不可恢复任务，再终止 Pod。进程级退出预算超时返回 DRAIN_TIMEOUT 并异常退出，不能阻止 Kubernetes 删除已经终止的 Pod。

## 共享副本切流与取消

受管 Host 启动时等待平台返回有效的 lineage。部署时先确保平台的 host-lineage 接口可达，配置足够的启动探针预算。平台暂时不可达时 Host 退避重试，期间不会接单。

启用保护切流前，两个池的所有 Host 都要先升级到支持共享取消的版本，使用相同的 runtimeId 和 PostgreSQL Journal。数据库账号需要建表和读写权限。首次访问时自动创建 weaver_run_cancellations。取消请求到达其他副本后，以 runtimeId 和 runId 幂等写入。202 表示已接收请求，最终结果以执行副本的回调为准。数据库写失败时返回 503。单机模式保持本地取消。

持有 Run 的 Host 每 200 毫秒批量查询一次，并在恢复、提交和结算时检查。取消不能撤销已完成的外部操作。正常结束后删除请求，晚到的孤立请求在同一 Runtime 后续写入时清理超过 30 天的记录。此机制不负责接管崩溃副本的执行。


## 执行隔离与升级

启用扩展的 Host 在就绪和切流前验证 SDK 导入与 Worker 启动。扩展必须实际导出组合中所有非 MCP 必选工具，执行前再检查含 MCP 的注册表。批准另一制品后，可直接用原版本新建部署，平台会按当前目录重新检查原制品与工具、策略及兼容性。

共享 PostgreSQL 下，会话沿用 c_ 前缀。没有顶层 conversationId 的受管独立调用使用 r_ 加 Run UUID，业务输入不能选择其他会话。升级前先排空旧进程，核对旧全局 Journal 中未完成的独立调用，避免在新命名空间重新执行。已完成的独立 Journal 仍保留以支持同一 Run 重试，清理前须确认不再需要恢复。

缓存预算按文件系统分配块、逻辑字节和每项至少 4 KiB 中的最大值计入目录和文件。冷安装在解包前核对可用块与 inode，优先清退空闲快照。容器卷配额可能小于文件系统报告的剩余空间，仍须为两份解包数据和目录项预留容量。
