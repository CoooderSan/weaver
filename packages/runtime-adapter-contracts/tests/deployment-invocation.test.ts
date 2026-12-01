import { readFile } from 'node:fs/promises';
import { resolve } from 'node:path';
import Ajv2020Module from 'ajv/dist/2020.js';
import addFormatsModule from 'ajv-formats';
import { describe, expect, it } from 'vitest';
import { parse as parseYaml } from 'yaml';
import { BindDeploymentInvocationKeyRequestSchema, CreateRunByInvocationKeyRequestSchema, DeploymentInvocationKeySchema, InvocationRunWaitQuerySchema } from '../src/index.js';

const id = '00000000-0000-4000-8000-000000000001';

describe('deployment invocation contracts', () => {
  it('keeps JSON Schema and generated strict nullable binding/request contracts aligned', async () => {
    const ajv = new Ajv2020Module.default({ strict: true });
    addFormatsModule.default(ajv);
    for (const name of ['runtime-adapter', 'platform-api']) {
      ajv.addSchema(JSON.parse(await readFile(resolve(import.meta.dirname, `../../../contracts/platform/schemas/${name}.schema.json`), 'utf8')));
    }
    const root = 'https://weaver.ecochain.dev/contracts/platform/v1/platform-api.schema.json#/$defs/';
    const bind = ajv.getSchema(`${root}BindDeploymentInvocationKeyRequest`);
    for (const key of ['abc', 'metrics-stock-test', `a${'0'.repeat(63)}`]) {
      expect(bind?.({ invocationKey: key })).toBe(true);
      expect(BindDeploymentInvocationKeyRequestSchema.safeParse({ invocationKey: key }).success).toBe(true);
    }
    for (const value of [{}, { invocationKey: null }, { invocationKey: 'ABC' }, { invocationKey: 'ab' },
      { invocationKey: ' abc' }, { invocationKey: 'abc\n' }, { invocationKey: '中文' }, { invocationKey: `a${'0'.repeat(64)}` },
      { invocationKey: 'abc', deploymentId: id }]) {
      expect(bind?.(value)).toBe(false);
      expect(BindDeploymentInvocationKeyRequestSchema.safeParse(value).success).toBe(false);
    }
    const read = ajv.getSchema(`${root}DeploymentInvocationKey`);
    for (const invocationKey of [null, 'abc']) {
      expect(read?.({ deploymentId: id, invocationKey })).toBe(true);
      expect(DeploymentInvocationKeySchema.safeParse({ deploymentId: id, invocationKey }).success).toBe(true);
    }
    expect(DeploymentInvocationKeySchema.safeParse({ deploymentId: id }).success).toBe(false);
    const run = ajv.getSchema(`${root}CreateRunByInvocationKeyRequest`);
    for (const input of [null, true, 1.2, 'text', [], {}, { quantity: '2.1', scope: [1, false] }]) {
      expect(run?.({ input })).toBe(true);
      expect(CreateRunByInvocationKeyRequestSchema.safeParse({ input }).success).toBe(true);
    }
    for (const value of [{}, { input: undefined }, { input: {}, deploymentId: id }]) {
      expect(run?.(value)).toBe(false);
      expect(CreateRunByInvocationKeyRequestSchema.safeParse(value).success).toBe(false);
    }
    const wait = ajv.getSchema(`${root}InvocationRunWaitQuery`);
    for (const waitSeconds of [0, 1, 30]) {
      expect(wait?.({ waitSeconds })).toBe(true);
      expect(InvocationRunWaitQuerySchema.safeParse({ waitSeconds }).success).toBe(true);
    }
    expect(wait?.({})).toBe(true);
    expect(InvocationRunWaitQuerySchema.safeParse({}).success).toBe(true);
    for (const value of [{ waitSeconds: -1 }, { waitSeconds: 31 }, { waitSeconds: 1.5 },
      { waitSeconds: '1' }, { extra: true }]) {
      expect(wait?.(value)).toBe(false);
      expect(InvocationRunWaitQuerySchema.safeParse(value).success).toBe(false);
    }
  });

  it('documents separate user-only binding/invocation routes and preserves the UUID route', async () => {
    const api = parseYaml(await readFile(resolve(import.meta.dirname, '../../../contracts/platform/openapi.yaml'), 'utf8')) as {
      security: unknown;
      paths: Record<string, Record<string, { parameters?: Array<{ name: string; in?: string }>; responses?: Record<string, unknown> }>>;
    };
    expect(api.security).toEqual([{ userIdentity: [] }]);
    const binding = api.paths['/api/v1/deployments/{deploymentId}/invocation-key'];
    expect(binding?.get?.responses?.['200']).toBeDefined();
    expect(Object.keys(binding?.put?.responses ?? {})).toEqual(expect.arrayContaining(['200', '201']));
    const run = api.paths['/api/v1/deployments/by-key/{invocationKey}/runs']?.post;
    expect(run?.parameters).toContainEqual(expect.objectContaining({ name: 'Idempotency-Key' }));
    expect(run?.parameters).toContainEqual(expect.objectContaining({ name: 'waitSeconds', in: 'query' }));
    expect(Object.keys(run?.responses ?? {})).toEqual(expect.arrayContaining(['200', '201', '202']));
    expect((api.paths['/api/v1/runs']?.post?.parameters ?? [])
        .some((parameter) => parameter.name === 'waitSeconds')).toBe(false);
    expect(api.paths['/api/v1/runs']?.post).toBeDefined();
  });
});
