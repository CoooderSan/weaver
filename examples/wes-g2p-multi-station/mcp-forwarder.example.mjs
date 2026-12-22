/**
 * 最小 MCP 转发示例：声明与 Agent 文档同名的 WES 工具槽，供 host 绑定真实 MCP。
 * 默认只打印槽位、allowlist 与 REST 对照表，绝不发起网络请求，也不读取真实账号。
 * 即使设置了 WES_GATEWAY_BASE_URL 也拒绝 fetch，避免把 example 当成仿真入口。
 */
import {
  PINNED_TOOLS,
  REMOTE_MCP_SLOT,
  TOOL_CATALOG_MAP,
  exampleDeploymentMcpServer,
} from './definition.mjs';

/**
 * 判断本示例是否被要求去连真实网关。
 * 连真实 WES 不在 example 职责内，发现绑定变量时直接失败关闭。
 *
 * @param {NodeJS.ProcessEnv} env 进程环境；只检查是否出现网关/密钥变量，不读取其值写入日志
 * @returns {string | null} 若应拒绝运行则返回原因码，否则 null
 */
function liveGatewayRefusalReason(env) {
  const blocked = ['WES_GATEWAY_BASE_URL', 'WES_TOKEN', 'WES_PASSWORD', 'WES_USERNAME'];
  const present = blocked.filter((name) => typeof env[name] === 'string' && env[name].length > 0);
  return present.length > 0 ? `wes-gateway-refused:${present.join(',')}` : null;
}

/**
 * 打印 host 应填写的 MCP 槽与 allowlist。
 * 不含真实 URL/密钥；Deployment 示例使用 .invalid 主机与 secretRef 名。
 *
 * @returns {void}
 */
function printHostBindingContract() {
  const deployment = exampleDeploymentMcpServer();
  console.log(JSON.stringify({
    remoteMcpSlots: [REMOTE_MCP_SLOT],
    toolAllowlist: [...PINNED_TOOLS],
    deploymentMcpServersExample: {
      ...deployment,
      url: '<host-fills-wes-mcp-url>',
      auth: { secretRef: deployment.auth.secretRef },
    },
    restMap: TOOL_CATALOG_MAP,
    rules: [
      'wes.picking.waitArrive waits on ARRIVE_EVENT; never sleep to fake arrival',
      'wes.station.heartbeat is ~30s while the station session is alive',
      'scanRack rack codes come only from waitArrive',
      'credentials stay host-bound and never enter the agent document',
    ],
  }, null, 2));
}

const refusal = liveGatewayRefusalReason(process.env);
if (refusal) {
  console.error(refusal);
  process.exit(1);
}
printHostBindingContract();
console.log('OK: example forwarder printed MCP slot and allowlist without contacting WES');
