import { readFile } from 'node:fs/promises';
import { resolve } from 'node:path';
import Ajv2020Module from 'ajv/dist/2020.js';
import addFormatsModule from 'ajv-formats';
import { describe, expect, it } from 'vitest';
import { parse as parseYaml } from 'yaml';
import { CreateAgentPublicationRequestSchema, PublicationProblemSchema } from '../src/index.js';

const digest = `sha256:${'a'.repeat(64)}`;
const source = { kind: 'prebuilt', runtimeId: '00000000-0000-0000-0000-000000000001', artifactId: 'report-v1', catalogDigest: digest };
const definition = { prompt: 'Analyze 中文 orders', tools: ['read_value'], inputSchema: { type: 'object', properties: {}, required: [], additionalProperties: false }, outputSchema: { type: 'string' } };
const declarative = { kind: 'declarative', runtimeId: source.runtimeId, compositionId: 'fixture/v1', catalogDigest: digest, runtimeReleaseDigest: digest, definition };

describe('publication structural contracts (approval and bounded Agent-data semantics remain server-owned)', () => {
  it('keeps JSON Schema and generated Zod aligned for both source kinds and fixed Problems', async () => {
    const schema = JSON.parse(await readFile(resolve(import.meta.dirname, '../../../contracts/platform/schemas/platform-api.schema.json'), 'utf8')) as { $id: string };
    const ajv = new Ajv2020Module.default({ allErrors: true, strict: true });
    addFormatsModule.default(ajv); ajv.addSchema(schema);
    const requestValidator = ajv.getSchema(`${schema.$id}#/$defs/CreateAgentPublicationRequest`);
    for (const value of [{ version: 'v1', source }, { version: 'v2', source: declarative }]) {
      expect(requestValidator?.(value)).toBe(true);
      expect(CreateAgentPublicationRequestSchema.safeParse(value).success).toBe(true);
    }
    for (const value of [
      { version: 'v1', source, endpoint: 'https://untrusted.invalid' },
      { version: 'v1', source: { ...source, artifactUri: 'file:///untrusted' } },
      { version: 'v1', source: { ...source, kind: 'import' } },
      { version: 'v1', source: { ...source, catalogDigest: 'sha256:BAD' } },
      { version: 'v1', source: { ...source, runtimeId: source.runtimeId.replace('00000000', 'AAAAAAAA') } },
      { version: '', source }, { version: 'bad\u0000label', source }, { version: 'v'.repeat(101), source },
      { version: 'v1', source: { ...declarative, definition: { ...definition, code: 'return 1' } } },
      { version: 'v1', source: { ...declarative, definition: { ...definition, tools: ['read_value', 'read_value'] } } },
      { version: 'v1', source: { ...declarative, definition: { ...definition, prompt: '' } } },
      { version: 'v1', source: { ...declarative, artifactId: 'mixed' } },
    ]) {
      expect(requestValidator?.(value), JSON.stringify(value)).toBe(false);
      expect(CreateAgentPublicationRequestSchema.safeParse(value).success, JSON.stringify(value)).toBe(false);
    }
    const problemValidator = ajv.getSchema(`${schema.$id}#/$defs/PublicationProblem`);
    const problem = { type: 'about:blank', title: 'Agent publication request could not be completed', status: 503, code: 'publication-host-unavailable' };
    expect(problemValidator?.(problem)).toBe(true);
    expect(PublicationProblemSchema.safeParse(problem).success).toBe(true);
    for (const value of [{ ...problem, code: 'unknown' }, { ...problem, body: 'private' }, { ...problem, status: 200 }]) {
      expect(problemValidator?.(value)).toBe(false);
      expect(PublicationProblemSchema.safeParse(value).success).toBe(false);
    }
  });

  it('preserves Unicode labels and rejects every ISO control, including a final newline', async () => {
    const schema = JSON.parse(await readFile(resolve(import.meta.dirname, '../../../contracts/platform/schemas/platform-api.schema.json'), 'utf8')) as { $id: string };
    const ajv = new Ajv2020Module.default({ allErrors: true, strict: true });
    addFormatsModule.default(ajv); ajv.addSchema(schema);
    const validate = ajv.getSchema(`${schema.$id}#/$defs/CreateAgentPublicationRequest`);
    for (const version of ['English-v1', '中文版本', '😀', '😀'.repeat(50), 'v'.repeat(100), String.fromCodePoint(0x10ffff)]) {
      expect(validate?.({ version, source }), JSON.stringify(version)).toBe(true);
      expect(CreateAgentPublicationRequestSchema.safeParse({ version, source }).success).toBe(true);
    }
    const controls = [...Array.from({ length: 32 }, (_, index) => index), ...Array.from({ length: 33 }, (_, index) => index + 127)];
    for (const code of controls) {
      for (const version of [`v${String.fromCodePoint(code)}`, `v${String.fromCodePoint(code)}1`]) {
        expect(validate?.({ version, source }), JSON.stringify(version)).toBe(false);
        expect(CreateAgentPublicationRequestSchema.safeParse({ version, source }).success).toBe(false);
      }
    }
    expect(validate?.({ version: 'v'.repeat(101), source })).toBe(false);
    expect(CreateAgentPublicationRequestSchema.safeParse({ version: 'v'.repeat(101), source }).success).toBe(false);
    // Structural JSON Schema counts codepoints; Java/Zod intentionally retain UTF-16 bounds.
    expect(validate?.({ version: '😀'.repeat(51), source })).toBe(true);
    expect(CreateAgentPublicationRequestSchema.safeParse({ version: '😀'.repeat(51), source }).success).toBe(false);
  });

  it('documents user-only publication, explicit idempotency and distinct creation/replay status', async () => {
    const api = parseYaml(await readFile(resolve(import.meta.dirname, '../../../contracts/platform/openapi.yaml'), 'utf8')) as {
      security: unknown;
      paths: Record<string, { post?: { security?: unknown; parameters: Array<{ name: string; required?: boolean }>; responses: Record<string, unknown> } }>;
    };
    const operation = api.paths['/api/v1/agents/{agentId}/publications']?.post;
    expect(operation?.security ?? api.security).toEqual([{ userIdentity: [] }]);
    expect(operation?.parameters).toContainEqual(expect.objectContaining({ name: 'Idempotency-Key', required: true }));
    expect(Object.keys(operation?.responses ?? {})).toEqual(expect.arrayContaining(['200', '201', '400', '409', '422', '503']));
  });
});

it('binds prebuilt code by exact hashes without granting caller-selected download URLs', async () => {
  const schema = JSON.parse(await readFile(resolve(import.meta.dirname, '../../../contracts/platform/schemas/platform-api.schema.json'), 'utf8')) as { $id: string };
  const ajv = new Ajv2020Module.default({ strict: true });
  addFormatsModule.default(ajv);
  ajv.addSchema(schema);
  const validate = ajv.getSchema(`${schema.$id}#/$defs/CreateAgentPublicationRequest`);
  const descriptor = { format: 'weaver-node-v1', harness: 'pi-durable', harnessVersion: '1.3.0',
    nodeVersion: '24.20.0', nodeModuleAbi: '137', platform: 'linux-x64', digest, manifestDigest: digest };
  const publication = (codeArtifact: unknown) => ({ version: 'code-1', source: {
    ...declarative, definition: { ...definition, codeArtifact },
  } });
  for (const code of [descriptor, null, { ...descriptor, uri: 'https://example.invalid' },
    { ...descriptor, digest: 'invalid' }, { ...descriptor, platform: 'linux-unknown' },
    { ...descriptor, nodeModuleAbi: 137 }, { ...descriptor, harnessVersion: '1.*' }]) {
    const valid = code === descriptor;
    expect(validate?.(publication(code))).toBe(valid);
    expect(CreateAgentPublicationRequestSchema.safeParse(publication(code)).success).toBe(valid);
  }
});
