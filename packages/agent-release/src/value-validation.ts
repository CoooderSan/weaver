import { canonicalData, parseCanonicalData, requireCondition, type JsonValue } from './canonical.js';
import { verifyAgentDocument, type AgentDocumentApproval } from './agent-document.js';

export interface AgentValueValidation {
  /** Returns a detached value. No coercion, default insertion or removal of unknown fields. */
  input(value: unknown): JsonValue;
  output(value: unknown): JsonValue;
}

/** Compile only the schema subset from an exact approved immutable Agent document. */
export function createAgentValueValidation(
  text: string, expectedDigest: string, approval: AgentDocumentApproval,
): AgentValueValidation {
  const document = verifyAgentDocument(text, expectedDigest, approval);
  const validate = (value: unknown, schema: JsonValue, code: string): JsonValue => {
    // Apply shared byte/depth/node/Unicode/integer limits before schema traversal, without
    // invoking caller accessors. The closure retains its own private approved schema copy.
    const detached = parseCanonicalData(canonicalData(value));
    requireCondition(matches(detached, schema), code);
    return detached;
  };
  return Object.freeze({
    input: (value: unknown) => validate(value, document.inputSchema, 'agent-input-schema-mismatch'),
    output: (value: unknown) => validate(value, document.outputSchema, 'agent-output-schema-mismatch'),
  });
}

function matches(value: JsonValue, schema: JsonValue): boolean {
  // Schema has already passed verifyAgentDocument; values are detached JSON, not live objects.
  const rule = schema as Record<string, JsonValue>;
  let accepted: boolean;
  switch (rule.type) {
    case 'null': accepted = value === null; break;
    case 'boolean': accepted = typeof value === 'boolean'; break;
    case 'string': accepted = typeof value === 'string'; break;
    case 'integer': accepted = typeof value === 'number' && Number.isSafeInteger(value); break;
    case 'array':
      accepted = Array.isArray(value) && value.every((item) => matches(item, rule.items!));
      break;
    case 'object': {
      if (value === null || typeof value !== 'object' || Array.isArray(value)) return false;
      const properties = rule.properties as Record<string, JsonValue>;
      accepted = (rule.required as string[]).every((key) => Object.hasOwn(value, key))
        && Object.keys(value).every((key) => Object.hasOwn(properties, key) && matches(value[key]!, properties[key]!));
      break;
    }
    default: return false;
  }
  return accepted && (!Array.isArray(rule.enum) || rule.enum.some((item) => item === value));
}
