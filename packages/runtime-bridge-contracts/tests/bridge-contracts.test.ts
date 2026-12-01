import { readFile } from 'node:fs/promises';
import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';
import {
  BridgeAcceptedSchema, BridgeCapabilitiesSchema, BridgeCancelRequestSchema, BridgeCapabilitySchema,
  BridgeEnvelopeSchema, BridgeErrorSchema, BridgeEventSchema, BridgeEventsRequestSchema, BridgeExecutionRequestSchema,
  BridgeRecoveryCandidatesRequestSchema, BridgeRecoveryCandidatesSchema, BridgeRecoveryRequestSchema,
  BridgeRecoverySchema, BridgeStatusRequestSchema, BridgeTerminalSchema, RUNTIME_BRIDGE_SCHEMA_VERSION,
  parseBridgeEnvelope,
} from '../src/index.js';

type GoldenVector = { name: string; valid: boolean; value: unknown };
const runId = '018e4ca7-79c2-7f01-b7a1-4df8ae61c2cb';
const revision = '018e4ca7-79c2-7f02-99d8-f950836f8d55';
const agent = '018e4ca7-79c2-7f03-a8fb-f71b19d73284';
const submit = { runId, deploymentRevisionId: revision, agentVersionId: agent, artifact: { uri: 'https://example.invalid/agent', digest: `sha256:${'a'.repeat(64)}`, manifest: {} }, input: {}, callbackBaseUrl: 'https://weaver.invalid/callback' };

describe('provider-neutral runtime bridge contracts', () => {
  it('round-trips versioned golden vectors and preserves SSOT payloads', async () => {
    const vectors = JSON.parse(await readFile(resolve(import.meta.dirname, 'golden-vectors.json'), 'utf8')) as GoldenVector[];
    for (const vector of vectors) {
      const parsed = BridgeEnvelopeSchema.safeParse(vector.value);
      expect(parsed.success, vector.name).toBe(vector.valid);
      if (vector.valid) expect(parseBridgeEnvelope(vector.value)).toEqual(vector.value);
    }
    expect(BridgeExecutionRequestSchema.parse({ schemaVersion: RUNTIME_BRIDGE_SCHEMA_VERSION, messageId: 'm', kind: 'request', operation: 'execute', capability: 'agent.execute', payload: submit }).payload).toEqual(submit);
  });

  it('uses the existing Run schemas for all product wire payloads', () => {
    expect(BridgeAcceptedSchema.shape.payload).toBeDefined();
    expect(BridgeEventSchema.shape.payload).toBeDefined();
    expect(BridgeTerminalSchema.shape.payload).toBeDefined();
    expect(BridgeCancelRequestSchema.safeParse({ schemaVersion: RUNTIME_BRIDGE_SCHEMA_VERSION, messageId: 'm', kind: 'request', operation: 'cancel', capability: 'run.cancel', payload: { runId, request: { requestedAt: '2026-09-30T12:00:00+08:00', reason: 'operator requested' } } }).success).toBe(true);
    expect(BridgeStatusRequestSchema.safeParse({ schemaVersion: RUNTIME_BRIDGE_SCHEMA_VERSION, messageId: 'm', kind: 'request', operation: 'status', capability: 'run.status', payload: { runId } }).success).toBe(true);
    expect(BridgeRecoveryRequestSchema.safeParse({ schemaVersion: RUNTIME_BRIDGE_SCHEMA_VERSION, messageId: 'm', kind: 'request', operation: 'recover', capability: 'run.recover', payload: { runId } }).success).toBe(true);
    expect(BridgeRecoveryRequestSchema.safeParse({ schemaVersion: RUNTIME_BRIDGE_SCHEMA_VERSION, messageId: 'm', kind: 'request', operation: 'recover', capability: 'run.recover', payload: { runId, observedCursor: -1 } }).success).toBe(false);
    expect(BridgeRecoveryCandidatesRequestSchema.safeParse({ schemaVersion: RUNTIME_BRIDGE_SCHEMA_VERSION, messageId: 'm', kind: 'request', operation: 'candidates', capability: 'run.recover', payload: { limit: 10 } }).success).toBe(true);
    expect(BridgeRecoveryCandidatesSchema.safeParse({ schemaVersion: RUNTIME_BRIDGE_SCHEMA_VERSION, messageId: 'm', kind: 'response', operation: 'candidates', capability: 'run.recover', payload: { schemaVersion: 'weaver.runtime-recovery-candidates.v1', runIds: [runId] } }).success).toBe(true);
    expect(BridgeRecoverySchema.safeParse({ schemaVersion: RUNTIME_BRIDGE_SCHEMA_VERSION, messageId: 'm', kind: 'response', operation: 'recover', capability: 'run.recover', payload: { schemaVersion: 'weaver.runtime-recovery.v1', runId, executionId: 'host-exec', executionAccepted: true, terminalSignal: 'AMBIGUOUS', observedAt: '2026-09-30T12:00:00+08:00', evidenceDigest: `sha256:${'a'.repeat(64)}`, uncertaintyReason: 'provider-timeout', observedCursor: -1, stateVersion: 1 } }).success).toBe(true);
  });

  it('rejects malformed recovery evidence and preserves exclusive event cursor bounds', () => {
    const valid = { schemaVersion: 'weaver.runtime-recovery.v1', runId, executionId: 'host-exec', executionAccepted: true, terminalSignal: 'NONE', observedAt: '2026-09-30T12:00:00+08:00', evidenceDigest: `sha256:${'a'.repeat(64)}`, observedCursor: -1, stateVersion: 0 };
    expect(BridgeRecoverySchema.safeParse({ schemaVersion: RUNTIME_BRIDGE_SCHEMA_VERSION, messageId: 'm', kind: 'response', operation: 'recover', capability: 'run.recover', payload: { ...valid, evidenceDigest: 'sha256:bad' } }).success).toBe(false);
    expect(BridgeRecoverySchema.safeParse({ schemaVersion: RUNTIME_BRIDGE_SCHEMA_VERSION, messageId: 'm', kind: 'response', operation: 'recover', capability: 'run.recover', payload: { ...valid, terminalSignal: 'SUCCEEDED' } }).success).toBe(false);
    expect(BridgeRecoveryCandidatesSchema.safeParse({ schemaVersion: RUNTIME_BRIDGE_SCHEMA_VERSION, messageId: 'm', kind: 'response', operation: 'candidates', capability: 'run.recover', payload: { schemaVersion: 'weaver.runtime-recovery-candidates.v1', runIds: [runId, runId] } }).success).toBe(false);
    expect(BridgeEventsRequestSchema.parse({ schemaVersion: RUNTIME_BRIDGE_SCHEMA_VERSION, messageId: 'm', kind: 'request', operation: 'events', capability: 'event.append', payload: { runId } }).payload.after).toBe(-1);
    expect(BridgeEventsRequestSchema.safeParse({ schemaVersion: RUNTIME_BRIDGE_SCHEMA_VERSION, messageId: 'm', kind: 'request', operation: 'events', capability: 'event.append', payload: { runId, after: -2 } }).success).toBe(false);
  });

  it('keeps capability and error unions closed', () => {
    expect(BridgeCapabilitiesSchema.safeParse({ capabilities: ['agent.execute', 'agent.execute'] }).success).toBe(false);
    expect(BridgeCapabilitySchema.safeParse('run.shell').success).toBe(false);
    expect(BridgeErrorSchema.safeParse({ code: 'secret-leak', message: 'no', retryable: false }).success).toBe(false);
  });
});
