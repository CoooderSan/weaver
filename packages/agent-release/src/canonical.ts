import { createHash } from 'node:crypto';

export const MAX_DOCUMENT_BYTES = 4 * 1024 * 1024;
export type JsonValue = null | boolean | number | string | JsonValue[] | { [key: string]: JsonValue };

/** Stable, non-sensitive rejection codes; never include input values or filesystem paths. */
export class ReleaseError extends Error {
  constructor(readonly code: string) {
    super(code);
    this.name = 'ReleaseError';
  }
}

export function requireCondition(condition: unknown, code: string): asserts condition {
  if (!condition) throw new ReleaseError(code);
}

export function validUnicode(value: string): boolean {
  for (let index = 0; index < value.length; index++) {
    const code = value.charCodeAt(index);
    if (code >= 0xd800 && code <= 0xdbff) {
      const next = value.charCodeAt(++index);
      if (!(next >= 0xdc00 && next <= 0xdfff)) return false;
    } else if (code >= 0xdc00 && code <= 0xdfff) return false;
  }
  return true;
}

export function object(value: unknown, keys: readonly string[]): Record<string, unknown> {
  requireCondition(value !== null && typeof value === 'object' && !Array.isArray(value), 'invalid-object');
  requireCondition(Object.getPrototypeOf(value) === Object.prototype || Object.getPrototypeOf(value) === null,
    'invalid-object');
  const entries = Object.getOwnPropertyDescriptors(value);
  requireCondition(Object.getOwnPropertySymbols(value).length === 0 && Object.keys(entries).length === keys.length
    && keys.every((key) => entries[key]?.enumerable && 'value' in entries[key]), 'invalid-fields');
  return value as Record<string, unknown>;
}

export function identifier(value: unknown): string {
  requireCondition(typeof value === 'string' && /^[a-zA-Z0-9][a-zA-Z0-9._:@/-]{0,127}$/.test(value), 'invalid-identifier');
  return value;
}

export function digest(value: unknown): string {
  requireCondition(typeof value === 'string' && /^sha256:[a-f0-9]{64}$/.test(value), 'invalid-digest');
  return value;
}

export function sha256(value: string | Uint8Array): string {
  return `sha256:${createHash('sha256').update(value).digest('hex')}`;
}

/** UTF-16 key order, JSON escaping, safe integer numbers only; not RFC 8785/JCS. */
export function canonicalData(value: unknown): string {
  let nodes = 0;
  let bytes = 0;
  const charge = (part: string): string => {
    bytes += Buffer.byteLength(part);
    requireCondition(bytes <= MAX_DOCUMENT_BYTES, 'document-limit');
    return part;
  };
  const visit = (input: unknown, depth: number): string => {
    requireCondition(depth <= 32 && ++nodes <= 100_000, 'document-limit');
    if (input === null) return charge('null');
    if (typeof input === 'boolean') return charge(input ? 'true' : 'false');
    if (typeof input === 'number') {
      requireCondition(Number.isSafeInteger(input) && !Object.is(input, -0), 'invalid-number');
      return charge(String(input));
    }
    if (typeof input === 'string') {
      requireCondition(input.length <= MAX_DOCUMENT_BYTES && validUnicode(input), 'invalid-string');
      return charge(JSON.stringify(input));
    }
    if (Array.isArray(input)) {
      requireCondition(Object.getPrototypeOf(input) === Array.prototype
        && input.length <= 100_000 && Object.keys(input).length === input.length
        && Object.getOwnPropertySymbols(input).length === 0, 'invalid-array');
      const descriptors = Object.getOwnPropertyDescriptors(input);
      requireCondition(Object.keys(descriptors).length === input.length + 1
        && Array.from({ length: input.length }, (_, index) => descriptors[String(index)])
          .every((descriptor) => descriptor?.enumerable && 'value' in descriptor), 'invalid-array');
      charge('[]' + ','.repeat(Math.max(0, input.length - 1)));
      const items: string[] = [];
      for (let index = 0; index < input.length; index++) items.push(visit(descriptors[String(index)]!.value, depth + 1));
      return '[' + items.join(',') + ']';
    }
    requireCondition(input !== null && typeof input === 'object', 'invalid-json');
    const keys = Object.keys(input).sort();
    const record = object(input, keys);
    charge('{}' + ','.repeat(Math.max(0, keys.length - 1)));
    return '{' + keys.map((key) => {
      requireCondition(validUnicode(key), 'invalid-string');
      return charge(JSON.stringify(key) + ':') + visit(record[key], depth + 1);
    }).join(',') + '}';
  };
  return visit(value, 0);
}

/** Must run in a trusted fixed bootstrap BEFORE importing release code. Not a sandbox. */
export function assertBootstrapEnvironment(environment: NodeJS.ProcessEnv = process.env,
  execArguments: readonly string[] = process.execArgv): void {
  requireCondition(!environment.NODE_PATH && !environment.NODE_OPTIONS, 'ambient-module-environment');
  requireCondition(!execArguments.some((argument) => /^(--(?:import|require|loader|experimental-loader|conditions|eval|print)(?:=|$)|-[rcep])/.test(argument)),
    'ambient-module-arguments');
}

export function parseCanonicalData(text: string): JsonValue {
  requireCondition(Buffer.byteLength(text) <= MAX_DOCUMENT_BYTES, 'document-limit');
  let value: unknown;
  try { value = JSON.parse(text); } catch { throw new ReleaseError('invalid-json'); }
  requireCondition(canonicalData(value) === text, 'noncanonical-document');
  return value as JsonValue;
}
