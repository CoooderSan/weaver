/**
 * WES 多站 G2P 拣货 Agent 的不可变文档源。
 * 工具名、MCP allowlist、Catalog 对照表必须保持同一份清单，供校验与 host 绑定复用。
 * 不包含网关地址、账号、token 或其它密钥。
 */

/** 发布用 composition；与 Runtime catalog 对齐时由运营方批准同一 id */
export const COMPOSITION_ID = 'ecochain/wes-g2p-multi-station/v1';

/**
 * 本机已注册 Runtime `local-pi-durable-wes-g2p` 的真实 release digest。
 * 发布到其它 Runtime 时必须换成那台 host 的 WEAVER_RUNTIME_RELEASE_DIGEST。
 */
export const PLACEHOLDER_RUNTIME_RELEASE_DIGEST = 'sha256:67e48c41686706fe06b154c385b640b611620191f13363d09007e1bc8e9209e8';

/**
 * 钉死的工具名，顺序即 MCP toolAllowlist 的权威顺序。
 * 与 Catalog 九个真页 action 一一对应，并外加到站等待与心跳。
 */
export const PINNED_TOOLS = Object.freeze([
  'wes.station.login',
  'wes.station.switchPicking',
  'wes.station.controlUpdate',
  'wes.picking.waitArrive',
  'wes.picking.scanRack',
  'wes.picking.confirmQuantity',
  'wes.picking.confirmPick',
  'wes.picking.confirmComplete',
  'wes.station.releasePod',
  'wes.station.logout',
  'wes.station.heartbeat',
]);

/**
 * 工具名对照 Catalog action 与 WES 路径。
 * waitArrive / heartbeat 不是 Catalog 真页 action，由 host MCP 转到站 SSE 与会话心跳。
 * path 只写网关之后的相对路径，不含 host，避免把环境地址写进仓库。
 */
export const TOOL_CATALOG_MAP = Object.freeze([
  {
    tool: 'wes.station.login',
    catalogAction: 'action.ec.wes.station.login',
    method: 'POST',
    path: '/gateway/wes/manage/station/login',
    notes: '指纹绑站；一站一会话',
  },
  {
    tool: 'wes.station.switchPicking',
    catalogAction: 'action.ec.wes.station.switchPicking',
    method: 'POST',
    path: '/gateway/wes/manage/station/switch-usage',
    notes: 'usage=PICKING',
  },
  {
    tool: 'wes.station.controlUpdate',
    catalogAction: 'action.ec.wes.station.controlUpdate',
    method: 'POST',
    path: '/gateway/wes/manage/station/control/update',
    notes: '登录后打开工作站控制',
  },
  {
    tool: 'wes.picking.waitArrive',
    catalogAction: null,
    method: 'SSE',
    path: null,
    notes: '等待本会话 ARRIVE_EVENT；禁止用固定 sleep 冒充到站；路径由 host MCP 按 WES 客户端事件流绑定',
  },
  {
    tool: 'wes.picking.scanRack',
    catalogAction: 'action.ec.wes.picking.scanRack',
    method: 'POST',
    path: '/gateway/admin/outbound/picking/rack/scanRack',
    notes: '货架编码只允许来自 waitArrive 返回的到站事件，禁止手填',
  },
  {
    tool: 'wes.picking.confirmQuantity',
    catalogAction: 'action.ec.wes.picking.confirmQuantity',
    method: 'POST',
    path: '/gateway/admin/outbound/picking/rack/confirmQuantity',
    notes: '与 confirmPick 之间插入 paceMs.confirmQuantityToPick',
  },
  {
    tool: 'wes.picking.confirmPick',
    catalogAction: 'action.ec.wes.picking.confirmPick',
    method: 'POST',
    path: '/gateway/admin/outbound/picking/confirmPick',
    notes: '仅在 confirmQuantity 之后、完成拣货确认',
  },
  {
    tool: 'wes.picking.confirmComplete',
    catalogAction: 'action.ec.wes.picking.confirmComplete',
    method: 'POST',
    path: '/gateway/admin/outbound/picking/confirmComplete',
    notes: '满箱：completed/station 只取分播格 ID，再 query/order/cell 与拣货单查询取 pickingOrderId、frameCellCode；禁止把格子 ID 当 pickingOrderId，禁止手填',
  },
  {
    tool: 'wes.station.releasePod',
    catalogAction: 'action.ec.wes.station.releasePod',
    method: 'POST',
    path: '/gateway/wes/exec/manage/release-pod',
    notes: '放车后回到 waitArrive',
  },
  {
    tool: 'wes.station.logout',
    catalogAction: 'action.ec.wes.station.logout',
    method: 'POST',
    path: '/gateway/wes/manage/station/logout',
    notes: '空闲退出或失败收尾时登出本站会话',
  },
  {
    tool: 'wes.station.heartbeat',
    catalogAction: null,
    method: 'POST',
    path: null,
    notes: '会话存活期间约 30s 一次；路径由 host MCP 按 WES 客户端心跳绑定，不能代替 waitArrive',
  },
]);

/** Extension remoteMcpSlots 模板；URL 与凭证只允许出现在 Deployment mcpServers */
export const REMOTE_MCP_SLOT = Object.freeze({
  id: 'wes-g2p',
  transport: 'streamable-http',
  required: true,
  description: 'Host-bound WES REST to MCP forwarder for G2P multi-station picking',
});

/**
 * 返回 Deployment 侧 mcpServers 示例。
 * url 使用保留的 .invalid 主机，auth 只给 secretRef 名；真实地址与密钥由 host 在部署时填写。
 *
 * @returns {object} 不含明文密钥的 mcpServers 条目
 */
export function exampleDeploymentMcpServer() {
  return {
    id: REMOTE_MCP_SLOT.id,
    transport: 'streamable-http',
    url: 'https://wes-mcp.example.invalid/mcp',
    auth: { secretRef: 'weaver/mcp/wes-g2p-token' },
    toolAllowlist: [...PINNED_TOOLS],
  };
}

export const INPUT_SCHEMA = Object.freeze({
  type: 'object',
  additionalProperties: false,
  required: ['stations', 'paceMs', 'idleExitMs'],
  properties: {
    stations: {
      type: 'array',
      items: { type: 'string' },
    },
    paceMs: {
      type: 'object',
      additionalProperties: false,
      required: ['confirmQuantityToPick'],
      properties: {
        confirmQuantityToPick: { type: 'integer' },
      },
    },
    idleExitMs: { type: 'integer' },
  },
});

export const OUTPUT_SCHEMA = Object.freeze({
  type: 'object',
  additionalProperties: false,
  required: ['results'],
  properties: {
    results: {
      type: 'array',
      items: {
        type: 'object',
        additionalProperties: false,
        required: ['station', 'status', 'pickedCount', 'failureReason'],
        properties: {
          station: { type: 'string' },
          status: { type: 'string', enum: ['completed', 'failed'] },
          pickedCount: { type: 'integer' },
          failureReason: { type: 'string' },
        },
      },
    },
  },
});

/** 校验用样例输入：不含真实仓编码约定以外的业务密钥 */
export const SAMPLE_INPUT = Object.freeze({
  stations: ['WS-01', 'WS-02'],
  paceMs: { confirmQuantityToPick: 800 },
  idleExitMs: 120000,
});

/** 校验用样例输出：覆盖完成与失败两种站结果 */
export const SAMPLE_OUTPUT = Object.freeze({
  results: [
    { station: 'WS-01', status: 'completed', pickedCount: 3, failureReason: '' },
    { station: 'WS-02', status: 'failed', pickedCount: 0, failureReason: 'login-rejected' },
  ],
});

/**
 * 返回 Agent prompt。
 * 约束按站扇出、Catalog 单站环路、唯一允许的节奏等待、以及禁止仿真 Java / 手填货架。
 *
 * @returns {string} 非空 prompt，长度远低于 64000 UTF-16 上限
 */
export function buildPrompt() {
  return [
    '你是 Ecochain WES 多站货到人（G2P）拣货业务 Agent。仿真入口通过 Weaver 调用本 Agent，不要再跑 SimulationOperationPicking，也不要调用任何仿真 Java。',
    '输入：stations 为工作站编码数组；paceMs.confirmQuantityToPick 为 confirmQuantity 与 confirmPick 之间唯一允许的节奏等待（整数毫秒）；idleExitMs 为空闲退出阈值（整数毫秒）。',
    '并行：按 stations 逻辑扇出。每一站独立会话，禁止共会话，禁止一个会话切站，禁止把 A 站登录态用到 B 站。指纹在 login 时绑站。',
    '工具只使用文档声明的钉死名字，由 host 绑定的 MCP 槽 wes-g2p 转发到 WES REST/SSE。不要走已弃用的 Higress。不要在结果、日志或工具参数里写入 token、密码、Cookie 或网关绝对地址。不要登录 input.stations 以外的工作站。',
    '单站顺序必须对齐 Catalog 真页环路：',
    '1) wes.station.login',
    '2) wes.station.switchPicking（usage=PICKING）',
    '3) wes.station.controlUpdate',
    '4) 循环：会话存活期间约每 30 秒调用 wes.station.heartbeat（心跳不能代替到站）。调用 wes.picking.waitArrive 等待本会话 ARRIVE_EVENT。禁止用 sleep / 固定延时冒充到站。',
    '5) 若已到站：wes.picking.scanRack，货架编码只能使用 waitArrive 返回的到站事件，禁止手填或猜测。然后 wes.picking.confirmQuantity；仅在此处等待 paceMs.confirmQuantityToPick 毫秒；再 wes.picking.confirmPick。wes.picking.confirmComplete 的 pickingOrderId 与 frameCellCode 只能来自 scanRack、query/order/cell 或拣货单查询；completed/station 的格子 ID 不得当作 pickingOrderId。然后 wes.station.releasePod。pickedCount 加一后回到步骤 4。',
    '6) 若 idleExitMs 内无到站且无在途货架/车子：先收口本站已满箱的 confirmComplete，再调用 wes.station.logout。waitArrive 尚未返回时不得 logout。idle 只表示本站暂时没车，不得假设 stationPickLoop idle 会自行整场 logout。',
    '一站工具失败或整场结束：必须由本 Agent 调用 wes.station.logout 关掉该站会话；status=failed 时 failureReason 写失败原因，其它站继续。成功或空闲退出：status=completed，failureReason 为空字符串，pickedCount 为实际完成次数（可以为 0）。',
    '输出必须是 { results: [{ station, status, pickedCount, failureReason }] }，每站一条，station 与输入编码一致。',
  ].join('\n');
}

/**
 * 组装待规范化的 agent-data 文档对象。
 *
 * @param {string} runtimeReleaseDigest 形如 sha256: 加 64 位小写十六进制；占位 digest 仅用于 example
 * @returns {object} 尚未 canonical 的 agent-data 对象
 */
export function buildAgentDocument(runtimeReleaseDigest = PLACEHOLDER_RUNTIME_RELEASE_DIGEST) {
  return {
    schemaVersion: 1,
    kind: 'agent-data',
    runtimeReleaseDigest,
    compositionId: COMPOSITION_ID,
    prompt: buildPrompt(),
    tools: [...PINNED_TOOLS],
    inputSchema: INPUT_SCHEMA,
    outputSchema: OUTPUT_SCHEMA,
  };
}
