import { createHash } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import { resolve } from 'node:path';

import Ajv2020Module from 'ajv/dist/2020.js';
import addFormatsModule from 'ajv-formats';
import { describe, expect, it } from 'vitest';
import { parse as parseYaml } from 'yaml';

import {
  RevisionPolicySchema,
  RevisionAdmissionManifestSchema,
  RevisionAdmissionArtifactSchema,
  RevisionAdmissionBundleSchema,
  RevisionAdmissionReceiptSchema,
  CodeArtifactTargetSchema,
  RuntimeAgentCompositionBaseSchema,
  RuntimeAgentCompositionSchema,
  RuntimePrebuiltAgentSchema,
  RuntimeAgentCatalogSchema,
  RevisionAdmissionErrorResponseSchema,
  RUNTIME_ADAPTER_SCHEMA_SHA256,
  RuntimeRemoteMcpAuthSchema,
  RuntimeRemoteMcpServerSchema,
  RunAcceptedSchema,
  RunCancelSchema,
  RunEventBatchSchema,
  RunEventSchema,
  RunResultSchema,
  RunStatusReportSchema,
  RunStatusSchema,
  SessionIdentitySchema,
  RunSubmitSchema,
  RuntimeHeartbeatSchema,
  RuntimeCollectionSchema,
  RuntimeRegistrationSchema,
  RuntimeRecoveryCandidatesSchema,
  RuntimeRecoveryObservationSchema,
  RuntimeSchema,
  StudioMetadataSchema,
} from '../src/index.js';

const Ajv2020 = Ajv2020Module.default;
const addFormats = addFormatsModule.default;

const runId = '018e4ca7-79c2-7f01-b7a1-4df8ae61c2cb';
const deploymentRevisionId = '018e4ca7-79c2-7f02-99d8-f950836f8d55';
const agentVersionId = '018e4ca7-79c2-7f03-a8fb-f71b19d73284';
const timestamp = '2026-09-04T08:15:30+08:00';
const digest = `sha256:${'a'.repeat(64)}`;
const runtimeHeartbeatIdentity = {
  runtimeInstanceId: 'runtime-production-1',
  incarnationId: '018e4ca7-79c2-7f04-a8fb-f71b19d73284',
  configDigest: `sha256:${'b'.repeat(64)}`,
};

const registration = {
  name: 'runtime-production',
  adapterVersion: '1.0.0',
  endpoint: 'https://runtime.example.com/adapter/v1',
  capabilities: ['runs.submit', 'runs.cancel', 'studio.bootstrap'],
  studio: {
    enabled: true,
    baseUrl: 'https://studio.example.com/',
    sessionDeepLink: 'weaver-v1',
    navigationVersion: '1.0.0',
  },
};

describe('generated Runtime Adapter contract', () => {
  it('exports a validator for every definition in the source schema', async () => {
    const source = await readFile(
      resolve(import.meta.dirname, '../../../contracts/platform/schemas/runtime-adapter.schema.json'),
      'utf8',
    );
    const schema = JSON.parse(source) as { $defs: Record<string, unknown> };
    const validators = {
      RevisionPolicySchema,
      RevisionAdmissionManifestSchema,
      RevisionAdmissionArtifactSchema,
      RevisionAdmissionBundleSchema,
      RevisionAdmissionReceiptSchema,
      CodeArtifactTargetSchema,
      RuntimeAgentCompositionBaseSchema,
      RuntimeAgentCompositionSchema,
      RuntimePrebuiltAgentSchema,
      RuntimeAgentCatalogSchema,
      RevisionAdmissionErrorResponseSchema,
      RunStatusSchema,
      SessionIdentitySchema,
      StudioMetadataSchema,
      RuntimeRegistrationSchema,
      RuntimeSchema,
      RuntimeHeartbeatSchema,
      RuntimeCollectionSchema,
      RuntimeRemoteMcpAuthSchema,
      RuntimeRemoteMcpServerSchema,
      RunSubmitSchema,
      RunAcceptedSchema,
      RunCancelSchema,
      RunStatusReportSchema,
      RunEventSchema,
      RunEventBatchSchema,
      RuntimeRecoveryCandidatesSchema,
      RuntimeRecoveryObservationSchema,
      RunResultSchema,
    };

    expect(Object.keys(validators).sort()).toEqual(
      Object.keys(schema.$defs).map((name) => `${name}Schema`).sort(),
    );
    expect(Object.values(validators).every((validator) => typeof validator.safeParse === 'function')).toBe(true);
  });

  it('records the exact source schema digest as drift evidence', async () => {
    const source = await readFile(
      resolve(import.meta.dirname, '../../../contracts/platform/schemas/runtime-adapter.schema.json'),
      'utf8',
    );

    expect(RUNTIME_ADAPTER_SCHEMA_SHA256).toBe(
      createHash('sha256').update(source).digest('hex'),
    );
  });

  it('validates runtime registration, materialized runtime, and heartbeat messages', () => {
    expect(RuntimeRegistrationSchema.parse(registration)).toEqual(registration);
    expect(RuntimeSchema.parse({
      ...registration,
      id: runId,
      health: 'healthy',
      lastHeartbeatAt: timestamp,
      createdAt: timestamp,
      deploymentAdmission: 'version-dependent',
    })).toMatchObject({ name: registration.name, health: 'healthy' });
    expect(RuntimeHeartbeatSchema.parse({
      observedAt: timestamp,
      health: 'degraded',
      adapterVersion: '1.0.1',
      capabilities: ['runs.submit'],
      ...runtimeHeartbeatIdentity,
    })).toMatchObject({ health: 'degraded' });
  });

  it('keeps session identity opaque without narrowing the v1 wire contract', () => {
    const identity = 'pi/@provider/会话-α';
    const envelopeSchemas = [
      [RunAcceptedSchema, { runId, acceptedAt: timestamp }],
      [RunStatusReportSchema, { runId, status: 'running', observedAt: timestamp }],
      [RunEventSchema, { runId, cursor: 0, type: 'run.started', occurredAt: timestamp, payload: {} }],
      [RunResultSchema, { runId, outcome: 'succeeded', completedAt: timestamp, artifacts: [] }],
    ] as const;

    for (const [schema, envelope] of envelopeSchemas) {
      expect(schema.safeParse({ ...envelope, sessionId: identity }).success).toBe(true);
      expect(schema.safeParse({ ...envelope, sessionId: '   ' }).success).toBe(true);
      expect(schema.safeParse({ ...envelope, sessionId: 'pi/\u001f/session' }).success).toBe(true);
      expect(schema.safeParse({ ...envelope, sessionId: '' }).success).toBe(false);
      expect(schema.safeParse({ ...envelope, sessionId: 'x'.repeat(256) }).success).toBe(false);
    }
    expect(SessionIdentitySchema.safeParse(identity).success).toBe(true);
  });

  it('uses the shared session identity contract in every callback envelope', async () => {
    const source = await readFile(
      resolve(import.meta.dirname, '../../../contracts/platform/schemas/runtime-adapter.schema.json'),
      'utf8',
    );
    const schema = JSON.parse(source) as {
      $id: string;
      $defs: Record<string, { properties?: Record<string, unknown> }>;
    };
    for (const name of ['RunAccepted', 'RunStatusReport', 'RunEvent', 'RunResult']) {
      expect(schema.$defs[name]?.properties?.sessionId).toEqual({ $ref: '#/$defs/SessionIdentity' });
    }

    const ajv = new Ajv2020({ allErrors: true, strict: true });
    addFormats(ajv);
    ajv.addSchema(schema);
    const validate = ajv.getSchema(`${schema.$id}#/$defs/SessionIdentity`);
    expect(validate?.('pi/@provider/会话-α')).toBe(true);
    expect(validate?.('   ')).toBe(true);
    expect(validate?.('pi/\u001f/session')).toBe(true);
    expect(validate?.('')).toBe(false);
    expect(validate?.('x'.repeat(256))).toBe(false);
  });

  it('keeps the draft 2020-12 Runtime schema aligned with the generated validator', async () => {
    const source = await readFile(
      resolve(import.meta.dirname, '../../../contracts/platform/schemas/runtime-adapter.schema.json'),
      'utf8',
    );
    const schema = JSON.parse(source) as {
      $id: string;
      $defs: {
        Runtime: { properties: Record<string, unknown> };
        RuntimeRegistration: { properties: Record<string, unknown> };
      };
    };
    const ajv = new Ajv2020({ allErrors: true, strict: true });
    addFormats(ajv);
    ajv.addSchema(schema);
    const validateRuntime = ajv.getSchema(`${schema.$id}#/$defs/Runtime`);
    const validateRegistration = ajv.getSchema(`${schema.$id}#/$defs/RuntimeRegistration`);
    const runtime = {
      ...registration,
      id: runId,
      health: 'healthy',
      lastHeartbeatAt: timestamp,
      createdAt: timestamp,
      deploymentAdmission: 'version-dependent',
    };

    expect(validateRuntime).toBeTypeOf('function');
    expect(validateRegistration).toBeTypeOf('function');
    expect(validateRuntime?.(runtime), validateRuntime?.errors?.map((error) => error.message).join(', ')).toBe(true);
    expect(RuntimeSchema.safeParse(runtime).success).toBe(true);

    const runtimeWithUnknownField = { ...runtime, unexpected: true };
    expect(validateRuntime?.(runtimeWithUnknownField)).toBe(false);
    expect(RuntimeSchema.safeParse(runtimeWithUnknownField).success).toBe(false);

    const runtimeWithInvalidIdentity = { ...runtime, id: 'not-a-uuid', health: 'paused' };
    expect(validateRuntime?.(runtimeWithInvalidIdentity)).toBe(false);
    expect(RuntimeSchema.safeParse(runtimeWithInvalidIdentity).success).toBe(false);

    const { id: _id, ...runtimeWithoutId } = runtime;
    expect(validateRuntime?.(runtimeWithoutId)).toBe(false);
    expect(RuntimeSchema.safeParse(runtimeWithoutId).success).toBe(false);
    expect(validateRegistration?.({ ...registration, unexpected: true })).toBe(false);

    const registrationProperties = schema.$defs.RuntimeRegistration.properties;
    const runtimeProperties = schema.$defs.Runtime.properties;
    expect(runtimeProperties).toMatchObject(registrationProperties);
  });

  it('enforces exact Studio capability combinations in JSON Schema and Zod', async () => {
    const source = await readFile(
      resolve(import.meta.dirname, '../../../contracts/platform/schemas/runtime-adapter.schema.json'),
      'utf8',
    );
    const schema = JSON.parse(source) as { $id: string };
    const ajv = new Ajv2020({ allErrors: true, strict: true });
    addFormats(ajv);
    ajv.addSchema(schema);
    const validateStudioMetadata = ajv.getSchema(`${schema.$id}#/$defs/StudioMetadata`);
    const disabledStudio = {
      enabled: false,
      sessionDeepLink: 'none',
    };
    const rootOnlyStudio = {
      enabled: true,
      baseUrl: 'https://studio.example.com/',
      sessionDeepLink: 'none',
    };
    const versionedNavigationStudio = registration.studio;
    const invalidStudioMetadata = [
      { enabled: false, sessionDeepLink: 'weaver-v1' },
      { enabled: true, sessionDeepLink: 'none' },
      { enabled: true, baseUrl: 'https://studio.example.com/', sessionDeepLink: 'weaver-v1' },
      { ...versionedNavigationStudio, navigationVersion: '' },
    ];

    expect(validateStudioMetadata).toBeTypeOf('function');
    for (const metadata of [disabledStudio, rootOnlyStudio, versionedNavigationStudio]) {
      expect(validateStudioMetadata?.(metadata), validateStudioMetadata?.errors?.map((error) => error.message).join(', ')).toBe(true);
      expect(StudioMetadataSchema.safeParse(metadata).success).toBe(true);
    }
    for (const metadata of invalidStudioMetadata) {
      expect(validateStudioMetadata?.(metadata)).toBe(false);
      expect(StudioMetadataSchema.safeParse(metadata).success).toBe(false);
    }
  });

  it('keeps heartbeat capability item constraints aligned in JSON Schema and Zod', async () => {
    const source = await readFile(
      resolve(import.meta.dirname, '../../../contracts/platform/schemas/runtime-adapter.schema.json'),
      'utf8',
    );
    const schema = JSON.parse(source) as {
      $id: string;
      $defs: {
        RuntimeRegistration: { properties: { capabilities: { items: unknown } } };
        RuntimeHeartbeat: { properties: { capabilities: { items: unknown } } };
      };
    };
    const ajv = new Ajv2020({ allErrors: true, strict: true });
    addFormats(ajv);
    ajv.addSchema(schema);
    const validateHeartbeat = ajv.getSchema(`${schema.$id}#/$defs/RuntimeHeartbeat`);
    const heartbeat = {
      observedAt: timestamp,
      health: 'healthy',
      adapterVersion: '1.0.0',
      capabilities: ['x'.repeat(120)],
      ...runtimeHeartbeatIdentity,
    };

    expect(schema.$defs.RuntimeHeartbeat.properties.capabilities.items).toEqual(
      schema.$defs.RuntimeRegistration.properties.capabilities.items,
    );
    expect(validateHeartbeat?.(heartbeat), validateHeartbeat?.errors?.map((error) => error.message).join(', ')).toBe(true);
    expect(RuntimeHeartbeatSchema.safeParse(heartbeat).success).toBe(true);
    for (const capability of ['', 'x'.repeat(121)]) {
      const invalidHeartbeat = { ...heartbeat, capabilities: [capability] };
      expect(validateHeartbeat?.(invalidHeartbeat)).toBe(false);
      expect(RuntimeHeartbeatSchema.safeParse(invalidHeartbeat).success).toBe(false);
    }
    for (const invalidIdentity of [
      { ...heartbeat, runtimeInstanceId: 'not/one-instance' },
      { ...heartbeat, incarnationId: 'not-a-uuid' },
      { ...heartbeat, configDigest: `sha256:${'A'.repeat(64)}` },
    ]) {
      expect(validateHeartbeat?.(invalidIdentity)).toBe(false);
      expect(RuntimeHeartbeatSchema.safeParse(invalidIdentity).success).toBe(false);
    }
    for (const field of ['runtimeInstanceId', 'incarnationId', 'configDigest'] as const) {
      const missingIdentity = Object.fromEntries(Object.entries(heartbeat)
        .filter(([key]) => key !== field));
      expect(validateHeartbeat?.(missingIdentity)).toBe(false);
      expect(RuntimeHeartbeatSchema.safeParse(missingIdentity).success).toBe(false);
    }
  });

  it('enforces exact available and unavailable Platform Studio link shapes', async () => {
    const [runtimeSource, platformSource] = await Promise.all([
      readFile(
        resolve(import.meta.dirname, '../../../contracts/platform/schemas/runtime-adapter.schema.json'),
        'utf8',
      ),
      readFile(
        resolve(import.meta.dirname, '../../../contracts/platform/schemas/platform-api.schema.json'),
        'utf8',
      ),
    ]);
    const runtimeSchema = JSON.parse(runtimeSource) as { $id: string };
    const platformSchema = JSON.parse(platformSource) as { $id: string };
    const ajv = new Ajv2020({ allErrors: true, strict: true });
    addFormats(ajv);
    ajv.addSchema(runtimeSchema);
    ajv.addSchema(platformSchema);
    const validateStudioLink = ajv.getSchema(`${platformSchema.$id}#/$defs/StudioLink`);
    const pinnedStudioRootLink = {
      available: true,
      url: 'https://studio.example.com/',
      sessionId: 'session-001',
      directNavigation: false,
    };

    expect(validateStudioLink).toBeTypeOf('function');
    expect(validateStudioLink?.(pinnedStudioRootLink), validateStudioLink?.errors?.map((error) => error.message).join(', ')).toBe(true);
    expect(validateStudioLink?.({ available: false, reason: 'Studio disabled' })).toBe(true);
    expect(validateStudioLink?.({ available: false, reason: 'Studio disabled', directNavigation: false })).toBe(true);
    expect(validateStudioLink?.({ available: true, sessionId: 'session-001', directNavigation: false })).toBe(false);
    expect(validateStudioLink?.({ ...pinnedStudioRootLink, reason: 'not exact' })).toBe(false);
    expect(validateStudioLink?.({ available: false, reason: 'Studio disabled', directNavigation: true })).toBe(false);
    expect(validateStudioLink?.({ available: false, reason: 'Studio disabled', url: 'https://studio.example.com/' })).toBe(false);
  });

  it('validates submit, acknowledgement, cancellation, status, events, and result messages', () => {
    const submit = {
      runId,
      deploymentRevisionId,
      agentVersionId,
      artifact: {
        uri: 'oci://registry.example.com/weaver/agents/demo:1.0.0',
        digest,
        manifest: { entrypoint: 'agent.main', runtime: 'python' },
      },
      input: { prompt: 'inspect this payload', attempts: 2 },
      connectionRefs: ['llm-primary', 'search-primary'],
      callbackBaseUrl: 'https://control.example.com/api/runtime-callbacks/v1',
    };
    const event = {
      runId,
      sessionId: 'session-001',
      cursor: 0,
      type: 'model.response.completed',
      occurredAt: timestamp,
      payload: { model: 'example-model', usage: { inputTokens: 42 } },
    };

    expect(RunSubmitSchema.parse(submit)).toEqual(submit);
    const documentCanonical = JSON.stringify({ codeArtifact: { digest } });
    const withCode = { ...submit, agent: { documentCanonical, codeArtifactDigest: digest } };
    expect(RunSubmitSchema.parse(withCode)).toEqual(withCode);
    expect(RunSubmitSchema.safeParse({ ...submit, agent: { documentCanonical, codeArtifactDigest: 'bad' } }).success).toBe(false);
    const legacy = { ...submit, agent: { documentCanonical: '{}' } };
    expect(RunSubmitSchema.parse(legacy)).toEqual(legacy);
    expect(RunAcceptedSchema.parse({ runId, sessionId: 'session-001', acceptedAt: timestamp })).toMatchObject({
      runId,
      sessionId: 'session-001',
    });
    expect(RunCancelSchema.parse({ requestedAt: timestamp, reason: 'user request' })).toBeTruthy();
    expect(RunStatusReportSchema.parse({
      runId,
      sessionId: 'session-001',
      status: 'running',
      observedAt: timestamp,
      message: 'model invocation started',
    })).toMatchObject({ runId, sessionId: 'session-001', status: 'running' });
    expect(RunEventSchema.parse(event)).toEqual(event);
    expect(RunEventBatchSchema.parse({ events: [event] })).toEqual({ events: [event] });
    expect(RunResultSchema.parse({
      runId,
      sessionId: 'session-001',
      outcome: 'succeeded',
      completedAt: timestamp,
      summary: 'Agent run completed',
      output: ['arbitrary', { nested: true }],
      artifacts: [{
        name: 'report.json',
        uri: 'https://artifacts.example.com/runs/report.json',
        mediaType: 'application/json',
        digest,
      }],
    })).toBeTruthy();
  });

  it('keeps intentionally open values and payload objects open', () => {
    const baseSubmit = {
      runId,
      deploymentRevisionId,
      agentVersionId,
      artifact: {
        uri: 'https://artifacts.example.com/agent.tar.gz',
        digest,
        manifest: { arbitrary: { nested: ['metadata'] } },
      },
      callbackBaseUrl: 'https://control.example.com/callbacks',
    };

    for (const input of [null, true, 7, 'text', ['nested'], { nested: true }]) {
      expect(RunSubmitSchema.safeParse({ ...baseSubmit, input }).success).toBe(true);
    }
    for (const output of [null, false, 8, 'text', ['nested'], { nested: true }]) {
      expect(RunResultSchema.safeParse({
        runId,
        sessionId: 'session-001',
        outcome: 'succeeded',
        completedAt: timestamp,
        output,
        artifacts: [],
      }).success).toBe(true);
    }
  });

  it('keeps optional RunResult.summary omission-only across JSON Schema and Zod', async () => {
    const source = await readFile(
      resolve(import.meta.dirname, '../../../contracts/platform/schemas/runtime-adapter.schema.json'),
      'utf8',
    );
    const schema = JSON.parse(source) as { $id: string };
    const ajv = new Ajv2020({ allErrors: true, strict: true });
    addFormats(ajv);
    ajv.addSchema(schema);
    const validate = ajv.getSchema(`${schema.$id}#/$defs/RunResult`);
    const result = {
      runId,
      sessionId: 'session-001',
      outcome: 'succeeded',
      completedAt: timestamp,
      artifacts: [],
    };

    expect(validate?.(result), JSON.stringify(validate?.errors)).toBe(true);
    expect(RunResultSchema.safeParse(result).success).toBe(true);
    expect(validate?.({ ...result, summary: null })).toBe(false);
    expect(RunResultSchema.safeParse({ ...result, summary: null }).success).toBe(false);
  });

  it('rejects unknown envelope fields, duplicate references, and malformed constrained values', () => {
    expect(RuntimeRegistrationSchema.safeParse({ ...registration, unexpected: true }).success).toBe(false);
    expect(RuntimeSchema.safeParse({
      ...registration,
      id: runId,
      health: 'healthy',
      createdAt: timestamp,
      unexpected: true,
    }).success).toBe(false);
    expect(RuntimeRegistrationSchema.safeParse({
      ...registration,
      capabilities: ['runs.submit', 'runs.submit'],
    }).success).toBe(false);
    expect(RuntimeRegistrationSchema.safeParse({ ...registration, endpoint: 'not a URI' }).success).toBe(false);
    expect(RuntimeHeartbeatSchema.safeParse({
      observedAt: 'not-a-date',
      health: 'healthy',
      adapterVersion: '',
      capabilities: ['same', 'same'],
      ...runtimeHeartbeatIdentity,
    }).success).toBe(false);
    expect(RuntimeHeartbeatSchema.safeParse({
      observedAt: timestamp,
      health: 'healthy',
      adapterVersion: '1.0.0',
      capabilities: [''],
      ...runtimeHeartbeatIdentity,
    }).success).toBe(false);
    expect(RuntimeHeartbeatSchema.safeParse({
      observedAt: timestamp,
      health: 'healthy',
      adapterVersion: '1.0.0',
      capabilities: ['x'.repeat(121)],
      ...runtimeHeartbeatIdentity,
    }).success).toBe(false);
    expect(RunSubmitSchema.safeParse({
      runId: 'not-a-uuid',
      deploymentRevisionId,
      agentVersionId,
      artifact: { uri: 'not a URI', digest: 'sha256:bad', manifest: {} },
      input: {},
      connectionRefs: ['same', 'same'],
      callbackBaseUrl: 'not a URI',
    }).success).toBe(false);
    expect(RunEventSchema.safeParse({
      runId,
      sessionId: 'session-001',
      cursor: -1,
      type: 'event',
      occurredAt: timestamp,
      payload: {},
    }).success).toBe(false);
    expect(RunStatusSchema.safeParse('paused').success).toBe(false);
  });

  it('requires fields that are required by the wire schema', () => {
    expect(RunSubmitSchema.safeParse({
      runId,
      deploymentRevisionId,
      agentVersionId,
      artifact: {
        uri: 'https://artifacts.example.com/agent.tar.gz',
        digest,
        manifest: {},
      },
      callbackBaseUrl: 'https://control.example.com/callbacks',
    }).success).toBe(false);
  });

  it('contains no operations-demo domain vocabulary in its public contract', async () => {
    const contractSources = await Promise.all([
      '../../../contracts/platform/openapi.yaml',
      '../../../contracts/platform/schemas/platform-api.schema.json',
      '../../../contracts/platform/schemas/runtime-adapter.schema.json',
      '../src/generated/runtime-adapter.ts',
    ].map((relativePath) => readFile(resolve(import.meta.dirname, relativePath), 'utf8')));
    const forbiddenTerms = ['incident', 'finding', 'grafana', 'outline', 'teable'];
    const publicContract = contractSources.join('\n').toLowerCase();

    for (const term of forbiddenTerms) {
      expect(publicContract).not.toContain(term);
    }
  });

  it('documents a run-bound refusal on temporary unavailability', async () => {
    const spec = parseYaml(await readFile(resolve(import.meta.dirname, '../../../contracts/platform/openapi.yaml'), 'utf8'));
    const unavailable = spec.paths['/runtime/v1/runs'].post.responses['503'];
    expect(unavailable.headers['X-Weaver-Run-Not-Accepted'].schema).toEqual({ type: 'string', format: 'uuid' });
  });

  it('separates user, Runtime, and Platform credentials in OpenAPI', async () => {
    const source = await readFile(
      resolve(import.meta.dirname, '../../../contracts/platform/openapi.yaml'),
      'utf8',
    );
    const openapi = parseYaml(source) as {
      security: Array<Record<string, unknown>>;
      paths: Record<string, Record<string, { security?: Array<Record<string, unknown>>; description?: string }>>;
      components: { securitySchemes: Record<string, { description?: string }> };
    };

    expect(openapi.security).toEqual([{ userIdentity: [] }]);
    for (const [path, pathItem] of Object.entries(openapi.paths)) {
      for (const operation of Object.values(pathItem)) {
        if (path.startsWith('/api/v1/')) expect(operation.security).toBeUndefined();
        if (path.startsWith('/internal/v1/')) expect(operation.security).toEqual([{ runtimeCredential: [] }]);
        if (path.startsWith('/runtime/v1/')) expect(operation.security).toEqual([{ platformCredential: [] }]);
      }
    }
    expect(openapi.components.securitySchemes.userIdentity?.description).toContain('end-user');
    expect(openapi.components.securitySchemes.runtimeCredential?.description).toContain('Runtime-to-Platform');
    expect(openapi.components.securitySchemes.platformCredential?.description).toContain('Platform-to-Runtime');

    const eventCallbackDescription = openapi.paths['/internal/v1/runs/{runId}/events']?.post?.description;
    expect(eventCallbackDescription).toContain('exact replay');
    expect(eventCallbackDescription).toContain('rejected and audited');
  });

  it('publishes the read-only Runtime result and cursor event operations', async () => {
    const source = await readFile(
      resolve(import.meta.dirname, '../../../contracts/platform/openapi.yaml'),
      'utf8',
    );
    const openapi = parseYaml(source) as {
      paths: Record<string, { get?: {
        operationId?: string;
        security?: Array<Record<string, unknown>>;
        parameters?: Array<{ name?: string; in?: string; schema?: Record<string, unknown> }>;
        responses?: Record<string, { headers?: Record<string, { schema?: Record<string, unknown> }> }>;
      } }>;
    };
    const result = openapi.paths['/runtime/v1/runs/{runId}/result']?.get;
    const events = openapi.paths['/runtime/v1/runs/{runId}/events']?.get;

    expect(result?.operationId).toBe('getRuntimeRunResult');
    expect(result?.security).toEqual([{ platformCredential: [] }]);
    expect(Object.keys(result?.responses ?? {})).toEqual(['200', '204', '400', '401', '404', '500']);
    expect(result?.responses?.['204']?.headers?.['Cache-Control']?.schema).toMatchObject({ const: 'no-store' });

    expect(events?.operationId).toBe('listRuntimeRunEvents');
    expect(events?.security).toEqual([{ platformCredential: [] }]);
    expect(Object.keys(events?.responses ?? {})).toEqual(['200', '400', '401', '404', '500']);
    expect(events?.parameters).toContainEqual(expect.objectContaining({
      name: 'after', in: 'query', schema: expect.objectContaining({ minimum: -1, default: -1 }),
    }));
  });
});
