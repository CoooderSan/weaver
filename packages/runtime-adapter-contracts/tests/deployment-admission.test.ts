import { readFile } from 'node:fs/promises';
import { resolve } from 'node:path';
import Ajv2020Module from 'ajv/dist/2020.js';
import addFormatsModule from 'ajv-formats';
import { describe, expect, it } from 'vitest';
import { parse as parseYaml } from 'yaml';
import { CreateManagedDeploymentRequestSchema, DeploymentAdmissionSchema, DeploymentAdmissionProblemSchema } from '../src/index.js';

const id = '00000000-0000-4000-8000-000000000001';
const digest = `sha256:${'a'.repeat(64)}`;
const policy = { policyId: 'fixture', policyVersion: 1, timeoutMs: 1000, maxOutputTokens: 128 };
const request = { name: 'Report 中文', agentVersionId: id, runtimeId: id, configuration: policy };
const admission = { deploymentId: id, deploymentRevisionId: id, agentVersionId: id, runtimeId: id, requestDigest: digest, admissionSource: 'host-receipt', status: 'pending', attempts: 0 };

describe('managed deployment structural contracts', () => {
  it('aligns JSON Schema and generated validators without expanding legacy configuration', async () => {
    const ajv = new Ajv2020Module.default({ allErrors: true, strict: true });
    addFormatsModule.default(ajv);
    for (const name of ['runtime-adapter', 'platform-api']) {
      ajv.addSchema(JSON.parse(await readFile(resolve(import.meta.dirname, `../../../contracts/platform/schemas/${name}.schema.json`), 'utf8')));
    }
    const root = 'https://weaver.ecochain.dev/contracts/platform/v1/platform-api.schema.json#/$defs/';
    const validate = ajv.getSchema(`${root}CreateManagedDeploymentRequest`);
    expect(validate?.(request)).toBe(true);
    expect(CreateManagedDeploymentRequestSchema.safeParse(request).success).toBe(true);
    for (const value of [
      { ...request, configuration: { ...policy, endpoint: 'http://untrusted.invalid' } },
      { ...request, configuration: { ...policy, policyVersion: 1.5 } },
      { ...request, configuration: { ...policy, timeoutMs: 0 } },
      { ...request, configuration: { ...policy, maxOutputTokens: 9007199254740992 } },
      { ...request, configuration: {} },
    ]) {
      expect(validate?.(value)).toBe(false);
      expect(CreateManagedDeploymentRequestSchema.safeParse(value).success).toBe(false);
    }
    const observe = ajv.getSchema(`${root}DeploymentAdmission`);
    const receipt = { requestDigest: digest, hostStateLineageId: id, admittedAt: '2026-09-06T00:00:00.000Z' };
    for (const value of [admission, { ...admission, status: 'ready', receipt }, { ...admission, status: 'unknown', reasonCode: 'host-unavailable', observedAt: receipt.admittedAt }]) {
      expect(observe?.(value)).toBe(true);
      expect(DeploymentAdmissionSchema.safeParse(value).success).toBe(true);
    }
    expect(observe?.({ ...admission, admissionSource: 'trusted-installed-preset', status: 'ready', observedAt: receipt.admittedAt })).toBe(true);
    expect(DeploymentAdmissionSchema.safeParse({ ...admission, admissionSource: 'trusted-installed-preset', status: 'ready', observedAt: receipt.admittedAt }).success).toBe(true);
    for (const value of [{ ...admission, receipt: null }, { ...admission, policy }, { ...admission, status: 'running' }, { ...admission, reasonCode: 'raw-host-error' }, { ...admission, admissionSource: 'other' }]) {
      expect(observe?.(value)).toBe(false);
      expect(DeploymentAdmissionSchema.safeParse(value).success).toBe(false);
    }
    expect(DeploymentAdmissionProblemSchema.safeParse({ type: 'about:blank', title: 'Unavailable', status: 409, code: 'managed-admission-required' }).success).toBe(true);
    expect(DeploymentAdmissionProblemSchema.safeParse({ type: 'about:blank', title: 'Unavailable', status: 409, code: 'private-error' }).success).toBe(false);
  });

  it('documents user-only asynchronous admission, stable replay and separate retry route', async () => {
    const api = parseYaml(await readFile(resolve(import.meta.dirname, '../../../contracts/platform/openapi.yaml'), 'utf8')) as {
      security: unknown;
      paths: Record<string, { get?: { responses: Record<string, unknown> }; post?: { parameters?: Array<{ name: string }>; responses: Record<string, unknown> } }>;
    };
    expect(api.security).toEqual([{ userIdentity: [] }]);
    expect(api.paths['/api/v1/deployments']?.post?.parameters).toContainEqual(expect.objectContaining({ name: 'Idempotency-Key' }));
    expect(Object.keys(api.paths['/api/v1/deployments']?.post?.responses ?? {})).toEqual(expect.arrayContaining(['200', '201']));
    expect(api.paths['/api/v1/deployments/{deploymentId}/admission']?.get?.responses['200']).toBeDefined();
    expect(api.paths['/api/v1/deployments/{deploymentId}/admission/retry']?.post?.responses['200']).toBeDefined();
  });
});
