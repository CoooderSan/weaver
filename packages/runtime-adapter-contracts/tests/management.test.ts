import { readFile } from 'node:fs/promises';
import { resolve } from 'node:path';
import Ajv2020Module from 'ajv/dist/2020.js';
import addFormatsModule from 'ajv-formats';
import { describe, expect, it } from 'vitest';
import { parse as parseYaml } from 'yaml';
import {
  RevisionAdmissionBundleSchema, RevisionAdmissionReceiptSchema, RevisionAdmissionErrorResponseSchema,
  RuntimeAgentCatalogSchema,
} from '../src/index.js';

const uuid = '00000000-0000-0000-0000-000000000001';
const digest = `sha256:${'1'.repeat(64)}`;
const manifest = { schemaVersion: 1, kind: 'agent-data', runtimeReleaseDigest: digest, compositionId: 'fixture/v1' };
const artifact = { uri: `weaver-agent-data:${digest}`, digest, manifest };
const policy = { policyId: 'fixture', policyVersion: 1, timeoutMs: 1000, maxOutputTokens: 128 };
const bundle = { schemaVersion: 1, runtimeId: uuid, deploymentRevisionId: uuid, agentVersionId: uuid,
  artifact, artifactDocumentCanonical: '{}', runtimeReleaseDigest: digest, compositionId: 'fixture/v1',
  policy, expectedHostStateLineageId: uuid, requestDigest: digest };
const receipt = { schemaVersion: 1, runtimeId: uuid, deploymentRevisionId: uuid, agentVersionId: uuid,
  artifact, runtimeReleaseDigest: digest, compositionId: 'fixture/v1', policy, requestDigest: digest,
  hostStateLineageId: uuid, admittedAt: '2026-09-06T00:00:00.000Z' };
const catalog = { schemaVersion: 1, runtimeId: uuid, hostStateLineageId: uuid,
  compositions: [{ runtimeReleaseDigest: digest, compositionId: 'fixture/v1', tools: ['read_value'], requiredTools: [], policies: [policy] }],
  prebuiltAgents: [{ artifactId: 'fixture', artifact, artifactDocumentCanonical: '{}' }], catalogDigest: digest };
describe('management structural data contracts', () => {
  it('aligns new JSON Schema and generated Zod validators without changing legacy UUID rules', async () => {
    const source = JSON.parse(await readFile(resolve(import.meta.dirname, '../../../contracts/platform/schemas/runtime-adapter.schema.json'), 'utf8')) as { $id: string };
    const ajv = new Ajv2020Module.default({ allErrors: true, strict: true });
    addFormatsModule.default(ajv); ajv.addSchema(source);
    const vectors = [
      { name: 'RevisionAdmissionBundle', validator: RevisionAdmissionBundleSchema, value: bundle,
        invalid: [{ ...bundle, unknown: true }, { ...bundle, runtimeId: uuid.toUpperCase().replace('00000000', 'AAAAAAAA') },
          { ...bundle, policy: { ...policy, timeoutMs: 0 } }, { ...bundle, policy: { ...policy, policyVersion: 1.5 } },
          { ...bundle, artifact: { ...artifact, uri: 'https://unapproved.invalid' } }, { ...bundle, schemaVersion: 2 }] },
      { name: 'RevisionAdmissionReceipt', validator: RevisionAdmissionReceiptSchema, value: receipt,
        invalid: [{ ...receipt, artifactDocumentCanonical: '{}' }, { ...receipt, admittedAt: '2026-09-06T08:00:00+08:00' },
          { ...receipt, expectedHostStateLineageId: uuid }] },
      { name: 'RuntimeAgentCatalog', validator: RuntimeAgentCatalogSchema, value: catalog,
        invalid: [{ ...catalog, endpoint: 'http://private.invalid' }, { ...catalog, compositions: [] },
          { ...catalog, prebuiltAgents: [{ ...catalog.prebuiltAgents[0], credentials: 'hidden' }] },
          { ...catalog, compositions: [{ ...catalog.compositions[0], tools: ['same', 'same'] }] }] },
      { name: 'RevisionAdmissionErrorResponse', validator: RevisionAdmissionErrorResponseSchema,
        value: { type: 'about:blank', title: 'Admission unavailable', status: 503, code: 'admission-unavailable' },
        invalid: [{ code: 'admission-unavailable' }, { type: 'about:blank', title: '/private/path', status: 503, code: 'admission-unavailable' }] },
    ];
    for (const vector of vectors) {
      const validate = ajv.getSchema(`${source.$id}#/$defs/${vector.name}`);
      expect(validate?.(vector.value)).toBe(true); expect(vector.validator.safeParse(vector.value).success).toBe(true);
      for (const invalid of vector.invalid) {
        expect(validate?.(invalid), `${vector.name} JSON Schema`).toBe(false);
        expect(vector.validator.safeParse(invalid).success, `${vector.name} Zod`).toBe(false);
      }
    }
  });

  it('publishes the user-facing native catalog route without legacy Host management routes', async () => {
    const source = parseYaml(await readFile(resolve(import.meta.dirname, '../../../contracts/platform/openapi.yaml'), 'utf8')) as {
      paths: Record<string, Record<string, { security?: unknown; responses: Record<string, { content?: Record<string, unknown> }> }>>;
    };
    expect(source.paths['/api/v1/runtimes/{runtimeId}/agent-catalog']?.get?.security).toBeUndefined();
    expect(source.paths['/runtime/v1/agent-catalog']).toBeUndefined();
    expect(source.paths['/runtime/v1/deployment-revisions/{revisionId}']).toBeUndefined();
  });

});
