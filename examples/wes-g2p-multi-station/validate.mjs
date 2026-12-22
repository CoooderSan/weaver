/**
 * WES 多站 G2P 拣货 Agent：生成 canonical 文档、计算 digest，并校验输入输出 schema。
 * 对照 examples/echo-agent/validate.mjs，证明不可变 Agent 文档可发布、可复现。
 */
import { writeFileSync } from 'node:fs';
import { resolve } from 'node:path';
import {
  agentDocumentDigest,
  canonicalAgentDocument,
  createAgentValueValidation,
  verifyAgentDocument,
} from '../../packages/agent-release/lib/index.js';
import {
  COMPOSITION_ID,
  PINNED_TOOLS,
  PLACEHOLDER_RUNTIME_RELEASE_DIGEST,
  SAMPLE_INPUT,
  SAMPLE_OUTPUT,
  TOOL_CATALOG_MAP,
  buildAgentDocument,
} from './definition.mjs';

const runtimeReleaseDigest = PLACEHOLDER_RUNTIME_RELEASE_DIGEST;
const document = buildAgentDocument(runtimeReleaseDigest);

const canonical = canonicalAgentDocument(document);
const digest = agentDocumentDigest(document);
const approval = {
  runtimeReleaseDigest,
  compositionId: COMPOSITION_ID,
  tools: [...PINNED_TOOLS],
  requiredTools: [...PINNED_TOOLS],
};

/**
 * 确认对照表覆盖全部钉死工具，且无额外名字。
 *
 * @param {readonly string[]} tools 文档声明的工具名
 * @param {readonly { tool: string }[]} catalogMap 工具对照表
 * @returns {void}
 */
function assertToolMapCoversAllowlist(tools, catalogMap) {
  const mapped = catalogMap.map((entry) => entry.tool);
  const missing = tools.filter((tool) => !mapped.includes(tool));
  const extra = mapped.filter((tool) => !tools.includes(tool));
  if (missing.length > 0 || extra.length > 0) {
    throw new Error(`tool-map-mismatch missing=${missing.join(',')} extra=${extra.join(',')}`);
  }
}

assertToolMapCoversAllowlist(PINNED_TOOLS, TOOL_CATALOG_MAP);

const out = resolve(import.meta.dirname, 'agent-document.json');
writeFileSync(out, canonical + '\n');

const verified = verifyAgentDocument(canonical, digest, approval);
const values = createAgentValueValidation(canonical, digest, approval);
values.input(SAMPLE_INPUT);
values.output(SAMPLE_OUTPUT);

console.log('compositionId :', verified.compositionId);
console.log('tools         :', verified.tools.join(', '));
console.log('agent digest  :', digest);
console.log('artifactUri   :', `weaver-agent-data:${digest}`);
console.log('canonical doc :', out);
console.log('mcp slot      : wes-g2p (host fills URL and credentials at Deployment)');
console.log('OK: wes-g2p multi-station agent document is valid and reproducible');
