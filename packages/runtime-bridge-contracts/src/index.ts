import {
  RunAcceptedSchema,
  RunCancelSchema,
  RunEventBatchSchema,
  RuntimeRecoveryCandidatesSchema,
  RuntimeRecoveryObservationSchema,
  RunResultSchema,
  RunStatusReportSchema,
  RunSubmitSchema,
  type RunAccepted,
  type RunCancel,
  type RunEventBatch,
  type RuntimeRecoveryCandidates,
  type RuntimeRecoveryObservation,
  type RunResult,
  type RunStatusReport,
  type RunSubmit,
} from '@ecochain/weaver-runtime-adapter-contracts';
import { z } from 'zod';

/** Bridge metadata is versioned independently; product payloads remain the Runtime Adapter SSOT. */
export const RUNTIME_BRIDGE_SCHEMA_VERSION = 'weaver.runtime-bridge.v1' as const;

const MessageIdSchema = z.string().regex(/^[A-Za-z0-9][A-Za-z0-9._:-]{0,159}$/u);

export const BridgeCapabilitySchema = z.enum([
  'agent.execute', 'run.cancel', 'run.status', 'run.recover', 'event.append', 'artifact.publish',
]);
export type BridgeCapability = z.infer<typeof BridgeCapabilitySchema>;

export const BridgeCapabilitiesSchema = z.object({
  capabilities: z.array(BridgeCapabilitySchema).min(1).max(32).refine(
    (values) => new Set(values).size === values.length,
    'capabilities must be unique',
  ),
}).strict();
export type BridgeCapabilities = z.infer<typeof BridgeCapabilitiesSchema>;

const BridgeErrorFields = {
  message: z.string().min(1).max(512),
  retryable: z.boolean(),
  diagnostic: z.string().max(2_000).optional(),
} as const;

export const BridgeErrorSchema = z.discriminatedUnion('code', [
  z.object({ ...BridgeErrorFields, code: z.literal('invalid-request') }).strict(),
  z.object({ ...BridgeErrorFields, code: z.literal('capability-denied') }).strict(),
  z.object({ ...BridgeErrorFields, code: z.literal('conflict') }).strict(),
  z.object({ ...BridgeErrorFields, code: z.literal('unavailable') }).strict(),
  z.object({ ...BridgeErrorFields, code: z.literal('timeout') }).strict(),
  z.object({ ...BridgeErrorFields, code: z.literal('cancelled') }).strict(),
  z.object({ ...BridgeErrorFields, code: z.literal('provider-failure') }).strict(),
  z.object({ ...BridgeErrorFields, code: z.literal('unknown-outcome') }).strict(),
  z.object({ ...BridgeErrorFields, code: z.literal('internal') }).strict(),
]);
export type BridgeError = z.infer<typeof BridgeErrorSchema>;

const EnvelopeFields = {
  schemaVersion: z.literal(RUNTIME_BRIDGE_SCHEMA_VERSION),
  messageId: MessageIdSchema,
} as const;
const RequestBaseSchema = z.object(EnvelopeFields).extend({ kind: z.literal('request') }).strict();

/** RunSubmit is passed losslessly; it is the only execute request identity. */
export const BridgeExecutionRequestSchema = RequestBaseSchema.extend({
  operation: z.literal('execute'), capability: z.literal('agent.execute'), payload: RunSubmitSchema,
}).strict();
export type BridgeExecutionRequest = z.infer<typeof BridgeExecutionRequestSchema>;

/** Cancellation targets a product run; runtime/session identity is never caller supplied. */
export const BridgeCancelRequestSchema = RequestBaseSchema.extend({
  operation: z.literal('cancel'), capability: z.literal('run.cancel'),
  payload: z.object({ runId: z.uuid(), request: RunCancelSchema }).strict(),
}).strict();
export type BridgeCancelRequest = z.infer<typeof BridgeCancelRequestSchema>;

export const BridgeStatusRequestSchema = RequestBaseSchema.extend({
  operation: z.literal('status'), capability: z.literal('run.status'),
  payload: z.object({ runId: z.uuid() }).strict(),
}).strict();
export type BridgeStatusRequest = z.infer<typeof BridgeStatusRequestSchema>;

export const BridgeRecoveryRequestSchema = RequestBaseSchema.extend({
  operation: z.literal('recover'), capability: z.literal('run.recover'),
  payload: z.object({ runId: z.uuid() }).strict(),
}).strict();
export type BridgeRecoveryRequest = z.infer<typeof BridgeRecoveryRequestSchema>;

/** Read-only candidate discovery; the host returns only durable Run identities. */
export const BridgeRecoveryCandidatesRequestSchema = RequestBaseSchema.extend({
  operation: z.literal('candidates'), capability: z.literal('run.recover'),
  payload: z.object({ limit: z.number().int().min(1).max(1024) }).strict(),
}).strict();
export type BridgeRecoveryCandidatesRequest = z.infer<typeof BridgeRecoveryCandidatesRequestSchema>;

/** Cursor-paged durable event observation. `after` is exclusive and -1 starts at the beginning. */
export const BridgeEventsRequestSchema = RequestBaseSchema.extend({
  operation: z.literal('events'), capability: z.literal('event.append'),
  payload: z.object({ runId: z.uuid(), after: z.number().int().min(-1).max(Number.MAX_SAFE_INTEGER).default(-1) }).strict(),
}).strict();
export type BridgeEventsRequest = z.infer<typeof BridgeEventsRequestSchema>;

export const BridgeRequestSchema = z.discriminatedUnion('operation', [
  BridgeExecutionRequestSchema, BridgeCancelRequestSchema, BridgeStatusRequestSchema, BridgeRecoveryRequestSchema,
  BridgeRecoveryCandidatesRequestSchema, BridgeEventsRequestSchema,
]);
export type BridgeRequest = z.infer<typeof BridgeRequestSchema>;

const ResponseBaseSchema = z.object(EnvelopeFields).extend({ kind: z.literal('response') }).strict();

export const BridgeAcceptedSchema = ResponseBaseSchema.extend({ operation: z.literal('accepted'), payload: RunAcceptedSchema }).strict();
export type BridgeAccepted = z.infer<typeof BridgeAcceptedSchema>;
export const BridgeStatusSchema = ResponseBaseSchema.extend({ operation: z.literal('status'), payload: RunStatusReportSchema }).strict();
export type BridgeStatus = z.infer<typeof BridgeStatusSchema>;
export const BridgeEventSchema = ResponseBaseSchema.extend({ operation: z.literal('events'), capability: z.literal('event.append'), payload: RunEventBatchSchema }).strict();
export type BridgeEvent = z.infer<typeof BridgeEventSchema>;
export const BridgeRecoveryCandidatesSchema = ResponseBaseSchema.extend({ operation: z.literal('candidates'), capability: z.literal('run.recover'), payload: RuntimeRecoveryCandidatesSchema }).strict();
export type BridgeRecoveryCandidates = z.infer<typeof BridgeRecoveryCandidatesSchema>;
export const BridgeRecoverySchema = ResponseBaseSchema.extend({ operation: z.literal('recover'), capability: z.literal('run.recover'), payload: RuntimeRecoveryObservationSchema }).strict();
export type BridgeRecovery = z.infer<typeof BridgeRecoverySchema>;
export const BridgeTerminalSchema = ResponseBaseSchema.extend({ operation: z.literal('result'), capability: z.literal('artifact.publish').optional(), payload: RunResultSchema }).strict();
export type BridgeTerminal = z.infer<typeof BridgeTerminalSchema>;
export const BridgeErrorResponseSchema = ResponseBaseSchema.extend({ operation: z.literal('error'), error: BridgeErrorSchema }).strict();
export type BridgeErrorResponse = z.infer<typeof BridgeErrorResponseSchema>;

export const BridgeEnvelopeSchema = z.union([
  BridgeRequestSchema, BridgeAcceptedSchema, BridgeStatusSchema, BridgeEventSchema, BridgeRecoveryCandidatesSchema,
  BridgeRecoverySchema, BridgeTerminalSchema, BridgeErrorResponseSchema,
]);
export type BridgeEnvelope = z.infer<typeof BridgeEnvelopeSchema>;
export type BridgePayload = RunSubmit | RunCancel | RunAccepted | RunStatusReport | RunEventBatch
  | RuntimeRecoveryCandidates | RuntimeRecoveryObservation | RunResult;

/** Application-facing client contract; transport implementations remain provider-neutral. */
export interface RuntimeBridgeClient {
  execute(request: RunSubmit): Promise<RunAccepted>;
  cancel(runId: string, request: RunCancel): Promise<void>;
  status(runId: string): Promise<RunStatusReport>;
  events(runId: string, after?: number): Promise<RunEventBatch>;
  result(runId: string): Promise<RunResult | undefined>;
  recoveryCandidates(limit: number): Promise<RuntimeRecoveryCandidates>;
  recover(runId: string): Promise<RuntimeRecoveryObservation>;
}

export function parseBridgeEnvelope(value: unknown): BridgeEnvelope {
  return BridgeEnvelopeSchema.parse(value);
}
