# 制品保留与历史基座重发

从仓库根目录执行。需要 Node 24、工作区的 pg 依赖和 PostgreSQL 客户端。使用受控的 PostgreSQL 环境配置或服务文件，避免在命令行传连接串或凭据。两条路径分开操作。独立 Agent 制品按下载字节摘要保留，旧共享镜像按镜像 digest 和 lockVersion 保留。

## 外部制品与镜像盘点

给只读数据库账号配置连接环境。创建 pins.json，四个数组都必须出现，元素为小写 sha256 摘要。把所有共享本仓库的环境、其他数据库和手工保留项纳入核对。示例空清单只适用于确认没有任何外部引用的试验。

```json
{"approvals":[],"checkpoints":[],"rollback":[],"external":[]}
```

- approvals 覆盖所有 Host 的批准清单和待激活候选。
- checkpoints 包含可恢复快照、可分叉任务、工作区引用。
- rollback 包含回退窗口内的制品和镜像，以及人工重发时提前固定的目标。
- external 包含部署中、排空中或其他系统仍引用的内容。缺少任一来源时停止清理。

```sh
node tools/agent-artifact-ops/retention.mjs plan /path/to/pins.json
```

工具在同一只读快照中使用 [Agent 引用查询](../../apps/platform-api/ops/code-artifact-retention.sql) 与 [镜像历史查询](../../apps/platform-api/ops/runtime-image-history.sql)。活跃部署、待准入或已准入版本、非 CLOSED 会话、非终态 Run 和结果未明的恢复记录均保留。镜像额外保护最近三个不同的成功 digest 和当前目标。任一拥有者需要同一内容时全部保留。REVIEW 只表示可以进一步核查，不授权远端删除。没有登记的对象不参与处理。

## 本地隔离演练

仅在独占的临时镜像目录执行。目录根必须有内容为 exclusive-v1 的 .weaver-local-mirror、上述 pins.json 和以摘要命名的 JSON 包。挂载的真实生产仓库不得标记为试验目录。写入者须使用同一目录的 .retention-lock 排他锁。在没有外部引用变动的维护窗口执行。

```sh
node tools/agent-artifact-ops/retention.mjs quarantine-local "$MIRROR" "$BUNDLE_DIGEST"
```

工具要求显式传入单个已审阅的包摘要。它重新读取数据库与外部保留清单，验证真实字节，在短事务中尝试取得共享表锁以防引用变动，忙时失败。锁模式要求维护账号拥有相应权限。最后原子更名为 .json.quarantine，保留物理文件和全部数据库历史。只处理本地 Agent 包，不能删除 Registry 镜像。发生中断后核实本地状态并复核锁的持有者。需要恢复时在同一维护窗口核对哈希，确认原路径尚未被占用，再将文件恢复为原名。远端正式回收交由有权限的制品服务按其事务和保留策略执行。

## 手动重发已有 Runtime 镜像

使用前先核对目标平台、Host 兼容性、会话恢复能力、仓库保留和 Operator 的滚动保护。此操作直接更新旧共享 Runtime 的数据库期望状态，整个数据库共用一个目标。不要用于切换业务 Deployment Revision。操作期间冻结并发发布和清理。此 SQL 适用于能处理最新目标与历史版本匹配的 Operator。

```sh
psql -X -v ON_ERROR_STOP=1 -f apps/platform-api/ops/runtime-image-history.sql
```

选择目标 version，核对当前 last_ready_version 和 event_id。只在当前状态为 ready 时进行。先在仓库保留目标及当前镜像，验证拉取得到的 OCI manifest 原始字节与不可变摘要一致。以下示例使用 skopeo 和 sha256sum，镜像引用由运维从受信目录按版本核对后提供。审核通过后才运行。

```sh
set -eu
work=$(mktemp -d)
trap 'rm -f "$work/manifest" && rmdir "$work"' EXIT
skopeo inspect --raw "docker://$IMAGE_REF" > "$work/manifest"
test "sha256:$(sha256sum "$work/manifest" | cut -d' ' -f1)" = "${IMAGE_REF##*@}"
psql -X -v expected_event="$EVENT_ID" -v expected_version="$CURRENT_VERSION" \
  -v target_version="$TARGET_VERSION" -v verified_image_ref="$IMAGE_REF" \
  -f apps/platform-api/ops/reissue-runtime-image.sql
```

事务与注册和构建使用同一 advisory lock。它比较预期事件、当前版本和目标镜像引用。缺失版本、镜像引用变化或过期的切换请求都会中止。目标已经生效时重复执行无新增事件。成功时仅调整 lock_state 并追加带操作账号和前序版本的 lock.updated。未重新发号、构建或改写历史记录。后续依赖注册仍按所有历史贡献重算并集。

核对控制面的 latest、Operator 事件及实际 Pod 镜像摘要、健康和真实调用结果。SQL 提交仅代表目标已选择。若需要回退，重新读取当前版本与事件，按相同步骤重发原镜像。未完成验证时保持镜像保留标记。

## 验证

```sh
docker pull postgres:16-alpine
node --test tools/agent-artifact-ops/retention.test.mjs
```

临时 PostgreSQL 使用真实 V32 迁移与精简业务表，覆盖五个镜像、跨应用共享、IDLE、引用释放、中途新增外部引用、错误字节、安全隔离、重发、过期请求和重复实验。镜像重发测试用本地测试引用，不访问真实 Registry。
