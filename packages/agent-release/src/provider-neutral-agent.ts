import { agentDocumentDigest, canonicalAgentDocument, normalizeAgentDocument, type AgentDocument } from './agent-document.js';
import type { JsonValue } from './canonical.js';

/**
 * The smallest authoring boundary for an Agent that can be published by
 * Weaver.  It contains data only: Pi/provider implementations are not
 * part of the Agent document and are selected by the admitted composition.
 */
export type ProviderNeutralAgentDefinition = Omit<AgentDocument, 'schemaVersion' | 'kind'>;

export interface ProviderNeutralAgentPublication {
  readonly document: AgentDocument;
  /** Declarative source body accepted by Weaver's publication endpoint. */
  readonly definition: Pick<AgentDocument, 'prompt' | 'tools' | 'inputSchema' | 'outputSchema' | 'codeArtifact'>;
  readonly documentCanonical: string;
  readonly documentDigest: `sha256:${string}`;
  readonly artifact: {
    readonly uri: `weaver-agent-data:sha256:${string}`;
    readonly digest: `sha256:${string}`;
    /** Canonical data bytes persisted by the publication layer. */
    readonly content: string;
    readonly manifest: {
      readonly schemaVersion: 1;
      readonly kind: 'agent-data';
      readonly runtimeReleaseDigest: `sha256:${string}`;
      readonly compositionId: string;
    };
  };
}

/**
 * Canonicalize a provider-neutral Agent definition into the immutable data
 * artifact consumed by Weaver publication/admission.  This helper performs no
 * loading, network access, model invocation or tool registration.
 */
export function publishProviderNeutralAgent(
  definition: ProviderNeutralAgentDefinition,
): ProviderNeutralAgentPublication {
  const document = normalizeAgentDocument({
    schemaVersion: 1,
    kind: 'agent-data',
    ...definition,
  });
  freezeJson(document);
  const documentCanonical = canonicalAgentDocument(document);
  const documentDigest = agentDocumentDigest(document) as `sha256:${string}`;
  const runtimeReleaseDigest = document.runtimeReleaseDigest as `sha256:${string}`;
  const manifest = Object.freeze({
    schemaVersion: 1 as const,
    kind: 'agent-data' as const,
    runtimeReleaseDigest,
    compositionId: document.compositionId,
  });
  const artifact = Object.freeze({
    uri: `weaver-agent-data:${documentDigest}` as `weaver-agent-data:sha256:${string}`,
    digest: documentDigest,
    content: documentCanonical,
    manifest,
  });
  return Object.freeze({
    document,
    definition: Object.freeze({
      ...(document.codeArtifact ? { codeArtifact: document.codeArtifact } : {}),
      prompt: document.prompt,
      tools: document.tools,
      inputSchema: document.inputSchema,
      outputSchema: document.outputSchema,
    }),
    documentCanonical,
    documentDigest,
    artifact,
  });
}

function freezeJson<T>(value: T): T {
  if (value !== null && typeof value === 'object') {
    for (const child of Object.values(value as Record<string, unknown>)) freezeJson(child);
    Object.freeze(value);
  }
  return value;
}

/**
 * A deliberately tiny example for contract/E2E tests.  It proves an Agent
 * can be authored without importing Ops business logic or a provider SDK.
 */
export function createProviderNeutralEchoAgent(runtimeReleaseDigest: `sha256:${string}`): ProviderNeutralAgentDefinition {
  const schema: JsonValue = {
    type: 'object',
    properties: { value: { type: 'string' } },
    required: ['value'],
    additionalProperties: false,
  };
  return {
    runtimeReleaseDigest,
    compositionId: 'provider-neutral/echo/v1',
    prompt: 'Return the supplied value unchanged.',
    tools: ['read_value'],
    inputSchema: schema,
    outputSchema: schema,
  };
}
