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

it('requires target and approvals together on explicitly declarative compositions only', async () => {
  const schema = JSON.parse(await readFile(new URL('../../../contracts/platform/schemas/runtime-adapter.schema.json', import.meta.url), 'utf8')) as { $id: string };
  const ajv = new Ajv2020Module.default({ allErrors: true, strict: true });
  addFormatsModule.default(ajv);
  ajv.addSchema(schema);
  const validate = ajv.getSchema(`${schema.$id}#/$defs/RuntimeAgentComposition`);
  const digest = `sha256:${'a'.repeat(64)}`;
  const composition = { runtimeReleaseDigest: digest, compositionId: 'fixture/v1', publicationMode: 'declarative',
    tools: [], requiredTools: [], policies: [{ policyId: 'fixture', policyVersion: 1, timeoutMs: 1000, maxOutputTokens: 128 }],
    approvedCodeArtifactDigests: [digest], codeArtifactTarget: { format: 'weaver-node-v1', harness: 'pi-durable',
      harnessVersion: '1.3.0', nodeVersion: '24.20.0', nodeModuleAbi: '137', platform: 'linux-x64' } };
  expect(validate?.(composition)).toBe(true);
  expect(RuntimeAgentCompositionSchema.parse(composition)).toEqual(composition);
  const invalid: Record<string, unknown>[] = [{ ...composition, publicationMode: 'prebuilt-only' }];
  for (const field of ['publicationMode', 'approvedCodeArtifactDigests', 'codeArtifactTarget']) {
    const partial: Record<string, unknown> = { ...composition };
    delete partial[field];
    invalid.push(partial);
  }
  for (const approvedCodeArtifactDigests of [[], ['invalid'], [digest, digest]]) {
    invalid.push({ ...composition, approvedCodeArtifactDigests });
  }
  for (const value of invalid) {
    expect(validate?.(value)).toBe(false);
    expect(RuntimeAgentCompositionSchema.safeParse(value).success).toBe(false);
  }
});
