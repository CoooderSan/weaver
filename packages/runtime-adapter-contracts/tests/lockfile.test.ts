import { readFile } from 'node:fs/promises';
import { resolve } from 'node:path';
import Ajv2020Module from 'ajv/dist/2020.js';
import addFormatsModule from 'ajv-formats';
import { describe, expect, it } from 'vitest';
import { parse as parseYaml } from 'yaml';
import {
  LockfileBuildFailedRequestSchema,
  LockfileBuildReadyRequestSchema,
  LockfileBuildRequestSchema,
  LockfileBuildResultSchema,
  LockfileContributionRequestSchema,
  LockfileContributionSchema,
  LockfileEventListSchema,
  LockfileLatestSchema,
  LockfileRetryRequestSchema,
  LockfileProblemSchema,
  LockfileVersionSchema,
} from '../src/index.js';

const digest = `sha256:${'a'.repeat(64)}`;
const imageRef = `registry.example.com/weaver-env@${digest}`;
const lockfile = 'lockfileVersion: \'9.0\'\nimporters:\n  .\n    dependencies:\n      left: 1.0.0\n';
const at = '2026-11-10T00:00:00.000Z';

type Operation = {
  operationId?: string;
  security?: unknown;
  parameters?: Array<{ name?: string; in?: string }>;
  requestBody?: { content?: { 'application/json'?: { schema?: { $ref?: string } } } };
  responses?: Record<string, { $ref?: string; content?: { 'application/json'?: { schema?: { $ref?: string } } } }>;
};

describe('lockfile control-plane contracts (B1 version assignment, B2 latest split)', () => {
  it('publishes the six lockfile routes with inherited userIdentity and per-operation runtimeCredential', async () => {
    const api = parseYaml(await readFile(resolve(import.meta.dirname, '../../../contracts/platform/openapi.yaml'), 'utf8')) as {
      security: unknown;
      paths: Record<string, Record<string, Operation>>;
    };
    expect(api.security).toEqual([{ userIdentity: [] }]);

    const contribution = api.paths['/api/v1/lockfiles/contributions']?.post;
    expect(contribution?.operationId).toBe('registerLockfileContribution');
    expect(contribution?.security).toBeUndefined();
    expect(contribution?.requestBody?.content?.['application/json']?.schema?.$ref)
      .toContain('LockfileContributionRequest');
    expect(Object.keys(contribution?.responses ?? {})).toEqual(expect.arrayContaining(['200', '201', '400', '409', '422']));

    const internals: Array<[string, string, string]> = [
      ['/internal/v1/lockfiles/latest', 'get', 'getLockfileLatest'],
      ['/internal/v1/lockfiles/{version}', 'get', 'getLockfileVersion'],
      ['/internal/v1/lockfiles/events', 'get', 'listLockfileEvents'],
      ['/internal/v1/lockfiles/retry', 'post', 'retryLockfileBuild'],
      ['/internal/v1/lockfiles/builds', 'post', 'reportLockfileBuild'],
    ];
    for (const [path, method, operationId] of internals) {
      const pathItem = api.paths[path];
      expect(pathItem?.parameters, path).toBeUndefined();
      const operation = pathItem?.[method];
      expect(operation?.operationId).toBe(operationId);
      expect(operation?.security).toEqual([{ runtimeCredential: [] }]);
    }

    expect(api.paths['/internal/v1/lockfiles/latest']?.get?.responses?.['200']?.content?.['application/json']?.schema?.$ref)
      .toContain('LockfileLatest');
    expect(api.paths['/internal/v1/lockfiles/latest']?.get?.responses?.['404']?.$ref)
      .toBe('#/components/responses/Problem');
    expect(api.paths['/internal/v1/lockfiles/{version}']?.get?.responses?.['404']?.$ref)
      .toBe('#/components/responses/Problem');
    expect(api.paths['/internal/v1/lockfiles/builds']?.post?.requestBody?.content?.['application/json']?.schema?.$ref)
      .toContain('LockfileBuildRequest');
  });

  it('keeps JSON Schema and generated Zod aligned for B1/B2 fields and lock Problem codes', async () => {
    const schema = JSON.parse(await readFile(resolve(import.meta.dirname, '../../../contracts/platform/schemas/platform-api.schema.json'), 'utf8')) as {
      $id: string;
      $defs: Record<string, { required?: string[]; properties?: Record<string, unknown> }>;
    };
    const ajv = new Ajv2020Module.default({ allErrors: true, strict: true });
    addFormatsModule.default(ajv);
    ajv.addSchema(schema);

    const contributionRequest = {
      sourceKind: 'platform', sourceId: 'weaver-root', version: 'v1', lockfile,
    };
    const contribution = {
      sourceKind: 'platform', sourceId: 'weaver-root', version: 'v1',
      contributionDigest: digest, stateDigest: digest, created: true, stateChanged: true,
    };
    const pendingLatest = {
      stateDigest: digest, content: lockfile, status: 'pending', lockVersion: null,
      lastReadyLockVersion: 3, buildAttempts: 0, lastFailureCode: null,
    };
    const readyLatest = {
      ...pendingLatest, status: 'ready', lockVersion: 4, lastReadyLockVersion: 4,
    };
    const version = {
      lockVersion: 4, stateDigest: digest, content: lockfile, imageRef, createdAt: at,
    };
    const changed = {
      id: 11, event: 'lock.changed', stateDigest: digest, lockVersion: null, imageRef: null, at,
    };
    const updated = {
      id: 12, event: 'lock.updated', stateDigest: digest, lockVersion: 4, imageRef, at,
    };
    const readyBuild = { stateDigest: digest, buildStatus: 'ready', imageRef };
    const failedBuild = { stateDigest: digest, buildStatus: 'failed', failureCode: 'BUILD_FAILED' };
    const readyResult = { lockVersion: 4, stateDigest: digest, status: 'ready' };
    const failedResult = { lockVersion: null, stateDigest: digest, status: 'failed' };
    const problem = {
      type: 'https://weaver.ecochain.dev/problems/lock-pin-required',
      title: 'Lockfile request could not be completed',
      status: 422,
      code: 'lock-pin-required',
    };

    const vectors = [
      { name: 'LockfileContributionRequest', validator: LockfileContributionRequestSchema, value: contributionRequest,
        invalid: [
          { ...contributionRequest, sourceKind: 'git' },
          { ...contributionRequest, lockVersion: 1 },
          { ...contributionRequest, lockfile: '' },
        ] },
      { name: 'LockfileContribution', validator: LockfileContributionSchema, value: contribution,
        invalid: [{ ...contribution, created: 'true' }, { ...contribution, endpoint: 'https://untrusted.invalid' }] },
      { name: 'LockfileLatest', validator: LockfileLatestSchema, value: pendingLatest,
        invalid: [
          (({ lockVersion: _lockVersion, ...rest }) => rest)(pendingLatest),
          { ...readyLatest, lockVersion: 0 },
          { ...pendingLatest, extra: true },
        ] },
      { name: 'LockfileVersion', validator: LockfileVersionSchema, value: version,
        invalid: [{ ...version, imageRef: 'latest' }, { ...version, lockVersion: 0 }] },
      { name: 'LockfileEventList', validator: LockfileEventListSchema, value: { items: [changed, updated] },
        invalid: [{ items: [{ ...changed, event: 'lock.failed' }] }, { items: [{ ...updated, extra: true }] }] },
      { name: 'LockfileBuildReadyRequest', validator: LockfileBuildReadyRequestSchema, value: readyBuild,
        invalid: [{ ...readyBuild, lockVersion: 1 }, { ...readyBuild, failureCode: 'BUILD_FAILED' }] },
      { name: 'LockfileRetryRequest', validator: LockfileRetryRequestSchema,
        value: { stateDigest: digest, expectedAttempts: 3 },
        invalid: [{ stateDigest: digest }, { stateDigest: digest, expectedAttempts: 2 },
          { stateDigest: digest, expectedAttempts: 2147483647 }] },
      { name: 'LockfileBuildFailedRequest', validator: LockfileBuildFailedRequestSchema, value: failedBuild,
        invalid: [{ ...failedBuild, expectedAttempts: 2147483647 }, { ...failedBuild, expectedAttempts: -1 }, { ...failedBuild, lockVersion: 1 }, { ...failedBuild, imageRef }, { ...failedBuild, failureCode: 'ROLL_TIMEOUT' }] },
      { name: 'LockfileBuildFailedRequest', validator: LockfileBuildFailedRequestSchema,
        value: { ...failedBuild, expectedAttempts: 3 }, invalid: [{ ...failedBuild, expectedAttempts: '1' }] },
      { name: 'LockfileBuildRequest', validator: LockfileBuildRequestSchema, value: readyBuild,
        invalid: [
          { ...readyBuild, lockVersion: 1 },
          { ...failedBuild, lockVersion: 1 },
          { stateDigest: digest, buildStatus: 'building' },
        ] },
      { name: 'LockfileBuildResult', validator: LockfileBuildResultSchema, value: readyResult,
        invalid: [{ ...readyResult, status: 'pending' }, { ...failedResult, extra: true }] },
      { name: 'LockfileProblem', validator: LockfileProblemSchema, value: problem,
        invalid: [{ ...problem, code: 'not-found' }, { ...problem, body: 'private' }, { ...problem, status: 200 }] },
    ];
    for (const vector of vectors) {
      const validate = ajv.getSchema(`${schema.$id}#/$defs/${vector.name}`);
      expect(validate?.(vector.value), `${vector.name} JSON Schema valid ${JSON.stringify(validate?.errors)}`).toBe(true);
      expect(vector.validator.safeParse(vector.value).success, `${vector.name} Zod valid`).toBe(true);
      for (const invalid of vector.invalid) {
        expect(validate?.(invalid), `${vector.name} JSON Schema ${JSON.stringify(invalid)}`).toBe(false);
        expect(vector.validator.safeParse(invalid).success, `${vector.name} Zod ${JSON.stringify(invalid)}`).toBe(false);
      }
    }

    expect(ajv.getSchema(`${schema.$id}#/$defs/LockfileLatest`)?.(readyLatest)).toBe(true);
    expect(LockfileLatestSchema.safeParse(readyLatest).success).toBe(true);
    expect(ajv.getSchema(`${schema.$id}#/$defs/LockfileBuildRequest`)?.(failedBuild)).toBe(true);
    expect(LockfileBuildRequestSchema.safeParse(failedBuild).success).toBe(true);
    expect(ajv.getSchema(`${schema.$id}#/$defs/LockfileBuildResult`)?.(failedResult)).toBe(true);
    expect(LockfileBuildResultSchema.safeParse(failedResult).success).toBe(true);

    expect(schema.$defs.LockfileLatest?.required).toEqual(expect.arrayContaining(['lockVersion', 'lastReadyLockVersion']));
    expect(schema.$defs.LockfileLatest?.properties?.lockVersion).toMatchObject({ type: ['integer', 'null'] });
    expect(schema.$defs.LockfileLatest?.properties?.lastReadyLockVersion).toMatchObject({ type: ['integer', 'null'] });
    expect(schema.$defs.LockfileBuildReadyRequest?.properties).not.toHaveProperty('lockVersion');
    expect(schema.$defs.LockfileBuildFailedRequest?.properties).not.toHaveProperty('lockVersion');
    expect(schema.$defs.LockfileProblem?.properties?.code).toMatchObject({
      enum: [
        'lock-invalid-request',
        'lock-pin-required',
        'lock-version-immutable',
        'lock-package-conflict',
        'lock-digest-mismatch',
        'lock-retry-exhausted',
      ],
    });
  });
});
