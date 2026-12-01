import { createHash } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import { resolve } from 'node:path';
import Ajv2020Module from 'ajv/dist/2020.js';
import addFormatsModule from 'ajv-formats';
import { describe, expect, it } from 'vitest';
import { parse as parseYaml } from 'yaml';
import * as contracts from '../src/index.js';

const id = '018e4ca7-79c2-7f01-b7a1-4df8ae61c2cb';
const timestamp = '2026-09-05T00:00:00Z';
const summary = {
  id, agentId: id, agentName: 'generic', agentVersionId: id, version: 'v1',
  deploymentId: id, deploymentName: 'sample', deploymentRevisionId: id, revision: 1,
  runtimeId: id, runtimeName: 'test-runtime', status: 'queued', createdAt: timestamp, updatedAt: timestamp,
};

describe('Platform read projections', () => {
  it('exports every platform definition with exact source digest', async () => {
    const source = await readFile(resolve(import.meta.dirname, '../../../contracts/platform/schemas/platform-api.schema.json'), 'utf8');
    const schema = JSON.parse(source) as { $defs: Record<string, unknown> };
    for (const name of Object.keys(schema.$defs)) {
      expect(contracts).toHaveProperty(name + 'Schema');
    }
    expect(contracts.PLATFORM_API_SCHEMA_SHA256).toBe(createHash('sha256').update(source).digest('hex'));
  });

  it('aligns AJV and Zod for query bounds, summary payload omission and safe configuration', async () => {
    const root = resolve(import.meta.dirname, '../../../contracts/platform/schemas');
    const runtime = JSON.parse(await readFile(resolve(root, 'runtime-adapter.schema.json'), 'utf8')) as { $id: string };
    const platform = JSON.parse(await readFile(resolve(root, 'platform-api.schema.json'), 'utf8')) as { $id: string };
    const ajv = new Ajv2020Module.default({ strict: true, allErrors: true });
    addFormatsModule.default(ajv);
    ajv.addSchema(runtime);
    ajv.addSchema(platform);
    const pairs = [
      ['RunSummary', contracts.RunSummarySchema, summary, { ...summary, input: { secret: 'omitted' } }],
      ['RunCollection', contracts.RunCollectionSchema, { items: [summary], nextCursor: null }, { items: [summary] }],
      ['RunListQuery', contracts.RunListQuerySchema, { status: 'queued', limit: 25 }, { status: 'unknown', limit: 101 }],
      ['SafeDeploymentConfiguration', contracts.SafeDeploymentConfigurationSchema,
        { timeoutMs: 60000, maxOutputTokens: 256 }, { timeoutMs: { token: 'secret' } }],
    ] as const;
    for (const [name, validator, good, bad] of pairs) {
      const validate = ajv.getSchema(platform.$id + '#/$defs/' + name);
      expect(validate?.(good), JSON.stringify(validate?.errors)).toBe(true);
      expect(validator.safeParse(good).success).toBe(true);
      expect(validate?.(bad)).toBe(false);
      expect(validator.safeParse(bad).success).toBe(false);
    }
    for (const configuration of [{ timeoutMs: 0 }, { maxOutputTokens: 1000001 }, { apiKey: 'secret' }]) {
      expect(contracts.SafeDeploymentConfigurationSchema.safeParse(configuration).success).toBe(false);
    }
  });

  it('documents every additive read endpoint and inherited user authentication', async () => {
    const source = await readFile(resolve(import.meta.dirname, '../../../contracts/platform/openapi.yaml'), 'utf8');
    const api = parseYaml(source) as { security: unknown; paths: Record<string, { get?: { operationId: string } }> };
    expect(api.security).toEqual([{ userIdentity: [] }]);
    for (const path of ['/api/v1/runs', '/api/v1/runs/{runId}/lineage', '/api/v1/agents/{agentId}',
      '/api/v1/deployments/{deploymentId}', '/api/v1/runtimes/{runtimeId}']) {
      expect(api.paths[path]?.get?.operationId).toBeTruthy();
    }
  });

  it('rejects credential-bearing Runtime and Studio URLs before they become public metadata', () => {
    for (const url of ['https://user:secret@example.com', 'https://example.com?token=secret', 'javascript:secret']) {
      expect(contracts.RuntimeRegistrationSchema.safeParse({
        name: 'sample', adapterVersion: '1', endpoint: url, capabilities: [],
        studio: { enabled: false, sessionDeepLink: 'none' },
      }).success).toBe(false);
      expect(contracts.StudioMetadataSchema.safeParse({
        enabled: true, baseUrl: url, sessionDeepLink: 'none',
      }).success).toBe(false);
    }
  });
});
