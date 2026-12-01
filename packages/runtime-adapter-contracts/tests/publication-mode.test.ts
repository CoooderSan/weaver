import { readFile } from 'node:fs/promises';
import Ajv2020Module from 'ajv/dist/2020.js';
import addFormatsModule from 'ajv-formats';
import { expect, it } from 'vitest';
import { RuntimeAgentCompositionSchema } from '../src/index.js';

it('keeps publicationMode exact, optional and default-free across JSON Schema and Zod', async () => {
  const schema = JSON.parse(await readFile(new URL('../../../contracts/platform/schemas/runtime-adapter.schema.json', import.meta.url), 'utf8')) as { $id: string };
  const ajv = new Ajv2020Module.default({ allErrors: true, strict: true });
  addFormatsModule.default(ajv);
  ajv.addSchema(schema);
  const validate = ajv.getSchema(`${schema.$id}#/$defs/RuntimeAgentComposition`);
  const legacy = { runtimeReleaseDigest: `sha256:${'a'.repeat(64)}`, compositionId: 'fixture/v1',
    tools: [], requiredTools: [], policies: [{ policyId: 'fixture', policyVersion: 1, timeoutMs: 1000, maxOutputTokens: 128 }] };
  for (const value of [legacy, { ...legacy, publicationMode: 'declarative' }, { ...legacy, publicationMode: 'prebuilt-only' }]) {
    const original = JSON.stringify(value);
    expect(validate?.(value)).toBe(true);
    expect(RuntimeAgentCompositionSchema.parse(value)).toEqual(value);
    expect(JSON.stringify(value)).toBe(original);
  }
  expect(RuntimeAgentCompositionSchema.parse(legacy)).not.toHaveProperty('publicationMode');
  for (const publicationMode of [null, true, 1, [], {}, '', 'unknown', 'PREBUILT-ONLY']) {
    const value = { ...legacy, publicationMode };
    expect(validate?.(value)).toBe(false);
    expect(RuntimeAgentCompositionSchema.safeParse(value).success).toBe(false);
  }
  expect(validate?.({ ...legacy, publicationMode: 'declarative', unknown: true })).toBe(false);
  expect(RuntimeAgentCompositionSchema.safeParse({ ...legacy, publicationMode: 'declarative', unknown: true }).success).toBe(false);
});
