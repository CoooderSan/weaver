# WES G2P multi-station picking agent

Weaver 业务 Agent：一次 Run 按多个工作站编码逻辑扇出，一站一会话地跑货到人拣货环路。仿真入口以后调用本 Agent，不再跑 `SimulationOperationPicking`。

本目录只声明 **prompt + 钉死工具名 + 输入输出 schema + MCP 槽**。WES 地址、账号、token 由 **host 在 Deployment 绑定**，永不写入 Agent 文档、本 README 或日志。不要用 Playwright，不要起浏览器。Catalog 单站真页环路在 test 仓维护，这里不改那个仓。

## 文件

| 路径 | 作用 |
| --- | --- |
| `agent-document.json` | canonical、digest 寻址的不可变 Agent 文档（由 `validate.mjs` 生成） |
| `definition.mjs` | compositionId、prompt、钉死工具、schema、Catalog 对照表 |
| `validate.mjs` | 规范化文档、计算 digest、校验样例输入输出 |
| `remote-mcp-slots.example.json` | Version 上的 Extension 槽模板（无 URL、无密钥） |
| `mcp-forwarder.example.mjs` | 打印槽位与 allowlist；拒绝连接真实 WES |

## 校验

先确保 `@ecochain/weaver-agent-release` 已构建（本仓库 `pnpm --dir packages/agent-release build`），然后：

```bash
node examples/wes-g2p-multi-station/validate.mjs
node examples/wes-g2p-multi-station/mcp-forwarder.example.mjs
```

本机暴露使用 Runtime `local-pi-durable-wes-g2p` 的真实 `runtimeReleaseDigest`（见 `definition.mjs`）。换一台 Runtime 时必须改成那台 host 的 digest，否则准入会因 code-release 不匹配而失败。

## 发布（Runtime → Agent → Version → Deployment）

运营方一次性发布：

```text
POST /api/v1/runtimes                         注册执行容量（真实 runtime digest）
POST /api/v1/agents                           注册 Agent 身份
POST /api/v1/agents/{agentId}/publications    发布本目录 agent-document.json 为不可变 Version
PUT  /api/v1/agent-versions/{id}/remote-mcp-slots   写入槽模板（见下）
POST /api/v1/deployments                      绑定 Version + Runtime + 填写 mcpServers
PUT  /api/v1/deployments/{id}/invocation-key  例如 wes-g2p-multi-station（绑定一次，不可改指）
```

槽模板（控制面元数据，**不是** agent-data digest 的一部分）：

```bash
curl -X PUT "$WEAVER_API/api/v1/agent-versions/$AGENT_VERSION_ID/remote-mcp-slots" \
  -H "Authorization: Bearer $WEAVER_TOKEN" \
  -H "Content-Type: application/json" \
  -d @examples/wes-g2p-multi-station/remote-mcp-slots.example.json
```

创建 Deployment 时，host 填写 sibling `mcpServers`（不要塞进 RevisionPolicy）：

- `id`: `wes-g2p`（必须与槽 id 一致）
- `transport`: `streamable-http`
- `url`: host 上的 WES→MCP 转发地址（本仓库只用 `https://wes-mcp.example.invalid/mcp` 作形态示例）
- `auth.secretRef`: host 密钥名，例如 `weaver/mcp/wes-g2p-token`；明文由 host 环境注入，永不入库
- `toolAllowlist`: 必须等于下面钉死工具表（与 `definition.mjs` 的 `PINNED_TOOLS` 相同）

`mcp-controller-starter` 默认只暴露 GET，拣货全是 POST，所以本期不改 WES 产品仓，由 **host 绑定的 MCP** 把同名工具转到 WES REST/SSE。不要走已弃用的 Higress。

## 调用

本机已暴露的 invocation key：

- `wes-g2p-multi-station`：既有 Deployment（compositionId 相同，工具名为短名 `login`/`logout` 等）
- `wes-g2p-oss-1`：本 example 文档（钉死 `wes.station.*` / `wes.picking.*`，idle 必须由 Agent 调 `wes.station.logout`）

二者都是 `POST /api/v1/deployments/by-key/{key}/runs`。MCP 槽 `wes-g2p` 由 host 填写，现网 WES 地址与账号只进本机 host 私有文件，不入库。现网绑定后 Run 会离开 queued；login 或 `GET /gateway/wes/exec/query/current-arrivals` 应返回 HTTP 200 且业务码 0。idle 结束必须由 Agent 调 `wes.station.logout`。不要 unique-hit `SIM-ST-01`。

```bash
curl -X POST "$WEAVER_API/api/v1/deployments/by-key/wes-g2p-multi-station/runs?waitSeconds=30" \
  -H "Authorization: Bearer $WEAVER_TOKEN" \
  -H "Idempotency-Key: wes-g2p-sim-001" \
  -H "Content-Type: application/json" \
  -d '{"input":{"stations":["WS-01","WS-02"],"paceMs":{"confirmQuantityToPick":800},"idleExitMs":120000}}'
```

`$WEAVER_TOKEN` 只存在于调用方环境。相同 `Idempotency-Key` 与相同 input 会回放原 Run，不会再开一排工作站。

## 输入 / 输出 schema

`additionalProperties` 均为 `false`。类型子集：object / array / string / integer / boolean / null。没有 `number`、`$ref`、`default`。

**input**

| 字段 | 类型 | 含义 |
| --- | --- | --- |
| `stations` | string[] | 工作站编码；按站扇出，一站一会话 |
| `paceMs.confirmQuantityToPick` | integer | 仅插入 confirmQuantity → confirmPick 的毫秒等待 |
| `idleExitMs` | integer | 无到站且无在途则 logout 的空闲毫秒 |

**output**

| 字段 | 类型 | 含义 |
| --- | --- | --- |
| `results[].station` | string | 工作站编码 |
| `results[].status` | string enum `completed` \| `failed` | 空闲登出或失败 |
| `results[].pickedCount` | integer | 本站完成拣货次数，可为 0 |
| `results[].failureReason` | string | 失败原因；`completed` 时为空字符串 |

## 钉死工具名 ↔ Catalog action ↔ WES 路径

MCP `toolAllowlist` 必须使用左列名字。相对路径不含 host。`waitArrive` 与 `heartbeat` 不是 Catalog 真页 action。

| Weaver tool | Catalog action | WES |
| --- | --- | --- |
| `wes.station.login` | `action.ec.wes.station.login` | POST `/gateway/wes/manage/station/login` |
| `wes.station.switchPicking` | `action.ec.wes.station.switchPicking` | POST `/gateway/wes/manage/station/switch-usage` `usage=PICKING` |
| `wes.station.controlUpdate` | `action.ec.wes.station.controlUpdate` | POST `/gateway/wes/manage/station/control/update` |
| `wes.picking.waitArrive` | （无；页面靠 SSE） | host MCP 等本会话 `ARRIVE_EVENT`；禁止固定 sleep 冒充到站 |
| `wes.picking.scanRack` | `action.ec.wes.picking.scanRack` | POST `/gateway/admin/outbound/picking/rack/scanRack`（货架编码只来自到站事件） |
| `wes.picking.confirmQuantity` | `action.ec.wes.picking.confirmQuantity` | POST `/gateway/admin/outbound/picking/rack/confirmQuantity` |
| `wes.picking.confirmPick` | `action.ec.wes.picking.confirmPick` | POST `.../picking/confirmPick` |
| `wes.picking.confirmComplete` | `action.ec.wes.picking.confirmComplete` | POST `.../picking/confirmComplete`（pickingOrderId/frameCellCode 来自 cell 与拣货单查询；completed/station 格子 ID 不得当 pickingOrderId） |
| `wes.station.releasePod` | `action.ec.wes.station.releasePod` | POST `/gateway/wes/exec/manage/release-pod` |
| `wes.station.logout` | `action.ec.wes.station.logout` | POST `/gateway/wes/manage/station/logout` |
| `wes.station.heartbeat` | （无） | host MCP 转发会话心跳，约 30s；不能代替 `waitArrive` |

单站顺序：login → switchPicking → controlUpdate →（heartbeat 并行保活）waitArrive → scanRack → confirmQuantity → **paceMs.confirmQuantityToPick** → confirmPick → confirmComplete → releasePod → 再 waitArrive；空闲 `idleExitMs` 无到站且无在途则 logout。

WES 约束：指纹绑站、一站一会话、心跳约 30s、到站等 SSE 不要 sleep 等车、不要手填货架编码。

## 与 test Catalog 的分工

| 仓 | 职责 |
| --- | --- |
| test Catalog | 九个真页 action 的单站环路合同；本 Agent **不改** 那个仓，也不写 Playwright |
| weaver-oss 本 example | 多站扇出的可 API 调用 Agent 文档、工具名 allowlist、MCP 槽声明 |
| host Deployment | 填写 WES MCP URL 与凭证，把 POST/SSE 转成上表工具 |

## 不要做

- 不要把密钥写进文档、README、日志、样例 JSON
- 不要连接真实 WES 来“试跑”本 example（`mcp-forwarder.example.mjs` 在发现网关/账号环境变量时会失败退出）
- 不要改 `apps/platform-api` 业务逻辑，不要改 WES/WMS 产品代码
- 不要实现仿真控制中心页面
