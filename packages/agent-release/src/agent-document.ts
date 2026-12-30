import { canonicalData, digest, identifier, object, parseCanonicalData, requireCondition, sha256,
  validUnicode, type JsonValue } from './canonical.js';

import { normalizeCodeArtifact, type CodeArtifact } from './code-artifact.js';

export interface AgentDocument {
  codeArtifact?: CodeArtifact;
  schemaVersion: 1;
  kind: 'agent-data';
  runtimeReleaseDigest: string;
  compositionId: string;
  prompt: string;
  tools: string[];
  inputSchema: JsonValue;
  outputSchema: JsonValue;
}
export interface AgentDocumentApproval {
  runtimeReleaseDigest: string;
  compositionId: string;
  tools: readonly string[];
  requiredTools: readonly string[];
}

/** Deliberately small schema vocabulary: no references, custom keywords, defaults or code. */
function validateSchema(value: JsonValue, depth = 0): void {
  requireCondition(depth <= 16 && value !== null && typeof value === 'object' && !Array.isArray(value), 'invalid-schema');
  const keys = Object.keys(value);
  const record = object(value, keys);
  requireCondition(keys.every((key) => ['type', 'properties', 'required', 'additionalProperties', 'items', 'enum'].includes(key)), 'unsupported-schema-keyword');
  requireCondition(['object', 'array', 'string', 'integer', 'boolean', 'null'].includes(String(record.type)), 'unsupported-schema-type');
  if (record.type === 'object') {
    requireCondition(record.additionalProperties === false && record.properties !== null && typeof record.properties === 'object'
      && !Array.isArray(record.properties) && Array.isArray(record.required) && !('items' in record), 'invalid-schema');
    const properties = record.properties as Record<string, JsonValue>;
    const required = record.required;
    requireCondition(Object.keys(properties).length <= 128 && required.length <= 128
      && new Set(required).size === required.length
      && required.every((key: unknown) => typeof key === 'string' && Object.hasOwn(properties, key)), 'invalid-schema');
    for (const child of Object.values(properties)) validateSchema(child, depth + 1);
  } else if (record.type === 'array') {
    requireCondition('items' in record && !('properties' in record) && !('required' in record)
      && !('additionalProperties' in record), 'invalid-schema');
    validateSchema(record.items as JsonValue, depth + 1);
  } else {
    requireCondition(!('items' in record) && !('properties' in record) && !('required' in record)
      && !('additionalProperties' in record), 'invalid-schema');
  }
  if ('enum' in record) {
    requireCondition(Array.isArray(record.enum) && record.enum.length > 0 && record.enum.length <= 128
      && record.enum.every((item: unknown) => record.type === 'null' ? item === null
        : record.type === 'integer' ? typeof item === 'number' && Number.isSafeInteger(item)
          : (record.type === 'string' || record.type === 'boolean') && typeof item === record.type), 'invalid-schema-enum');
    requireCondition(new Set(record.enum.map((item: unknown) => canonicalData(item))).size === record.enum.length, 'invalid-schema-enum');
  }
}

export function normalizeAgentDocument(value: unknown): AgentDocument {
  // Canonical round-trip rejects accessors/prototypes, cycles, unsafe numbers and malformed Unicode,
  // and detaches caller-owned objects before returning validated data.
  const detached = parseCanonicalData(canonicalData(value));
  const hasCode = detached !== null && typeof detached === 'object' && Object.hasOwn(detached, 'codeArtifact');
  const record = object(detached, [...(hasCode ? ['codeArtifact'] : []), 'schemaVersion', 'kind', 'runtimeReleaseDigest', 'compositionId', 'prompt', 'tools', 'inputSchema', 'outputSchema']);
  requireCondition(record.schemaVersion === 1 && record.kind === 'agent-data', 'unsupported-agent-format');
  requireCondition(typeof record.prompt === 'string' && record.prompt.trim().length > 0 && record.prompt.length <= 64_000
    && validUnicode(record.prompt), 'invalid-prompt');
  requireCondition(Array.isArray(record.tools) && record.tools.length <= 128, 'invalid-tools');
  const tools = record.tools.map((item: unknown) => identifier(item));
  requireCondition(new Set(tools).size === tools.length, 'invalid-tools');
  const inputSchema = record.inputSchema as JsonValue;
  const outputSchema = record.outputSchema as JsonValue;
  validateSchema(inputSchema);
  validateSchema(outputSchema);
  return { schemaVersion: 1, kind: 'agent-data', runtimeReleaseDigest: digest(record.runtimeReleaseDigest),
    ...(hasCode ? { codeArtifact: normalizeCodeArtifact(record.codeArtifact) } : {}),
    compositionId: identifier(record.compositionId), prompt: record.prompt, tools: tools.sort(), inputSchema, outputSchema };
}

export function canonicalAgentDocument(value: unknown): string { return canonicalData(normalizeAgentDocument(value)); }
export function agentDocumentDigest(value: unknown): string { return sha256(canonicalAgentDocument(value)); }

/**
 * Admission validation for an agent-data document only.
 * document.tools must be a subset of approval.tools and must include approval.requiredTools.
 * An empty approval.tools list still admits no extra names. This function does not evaluate
 * Deployment toolAllowlist and does not register host MCP tools.
 *
 * @param text canonical agent-data document
 * @param expectedDigest digest stored on the admission record; must match text
 * @param approval composition capability set from the catalog
 * @returns the verified document
 */
export function verifyAgentDocument(text: string, expectedDigest: string, approval: AgentDocumentApproval): AgentDocument {
  const document = normalizeAgentDocument(parseCanonicalData(text));
  requireCondition(canonicalAgentDocument(document) === text, 'noncanonical-agent-document');
  requireCondition(sha256(text) === digest(expectedDigest), 'agent-digest-mismatch');
  requireCondition(document.runtimeReleaseDigest === digest(approval.runtimeReleaseDigest), 'code-release-mismatch');
  requireCondition(document.compositionId === approval.compositionId, 'composition-mismatch');
  requireCondition(document.tools.every((tool) => approval.tools.includes(tool))
    && approval.requiredTools.every((tool) => document.tools.includes(tool)), 'tool-capability-mismatch');
  return document;
}
