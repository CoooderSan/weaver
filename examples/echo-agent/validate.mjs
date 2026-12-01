/**
 * 最小 demo Agent：provider-neutral echo agent。
 * 用 agent-release SDK 生成 canonical 文档、计算摘要，并做一次完整校验，
 * 证明 GitHub 仓库的「不可变 Agent 文档」链路开箱可用。
 */
import { writeFileSync } from 'node:fs';
import { resolve } from 'node:path';
import {
  agentDocumentDigest,
  canonicalAgentDocument,
  verifyAgentDocument,
} from '../../packages/agent-release/lib/index.js';

const runtimeReleaseDigest = 'sha256:' + 'a'.repeat(64);
const document = {
  schemaVersion: 1,
  kind: 'agent-data',
  runtimeReleaseDigest,
  compositionId: 'provider-neutral/echo/v1',
  prompt: 'Return the supplied value unchanged.',
  tools: ['read_value'],
  inputSchema: {
    type: 'object',
    properties: { value: { type: 'string' } },
    required: ['value'],
    additionalProperties: false,
  },
  outputSchema: {
    type: 'object',
    properties: { value: { type: 'string' } },
    required: ['value'],
    additionalProperties: false,
  },
};

const canonical = canonicalAgentDocument(document);
const digest = agentDocumentDigest(document);
const approval = {
  runtimeReleaseDigest,
  compositionId: 'provider-neutral/echo/v1',
  tools: ['read_value'],
  requiredTools: ['read_value'],
};

// 写 canonical 文档到磁盘（这就是可发布的不可变 Agent 文档）
const out = resolve(import.meta.dirname, 'agent-document.json');
writeFileSync(out, canonical + '\n');

// 完整校验：canonical 往返 + digest + 批准项
const verified = verifyAgentDocument(canonical, digest, approval);
console.log('compositionId :', verified.compositionId);
console.log('tools         :', verified.tools.join(', '));
console.log('agent digest  :', digest);
console.log('artifactUri   :', `weaver-agent-data:${digest}`);
console.log('canonical doc :', out);
console.log('OK: demo agent document is valid and reproducible');
