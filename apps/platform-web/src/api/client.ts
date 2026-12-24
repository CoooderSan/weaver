import {
  AgentTemplateSchema, AgentTemplateVersionSchema, AgentTemplatePageSchema, AgentTemplateVersionPageSchema, AgentTemplateProblemSchema,
  DeploymentInvocationKeySchema,
  RuntimeAgentCatalogSchema,
  DeploymentAdmissionSchema,
  PublicationProblemSchema,
  DeploymentAdmissionProblemSchema,
  AgentCollectionSchema,
  AgentDefinitionSchema,
  AgentVersionCollectionSchema,
  AgentVersionSchema,
  DeploymentCollectionSchema,
  DeploymentSchema,
  DeploymentDetailSchema,
  RunSummarySchema,
  ConversationSchema,
  ConversationTurnSchema,
  ConversationTurnCollectionSchema,
  RunCollectionSchema,
  ProblemSchema,
  RunSchema,
  RunEventBatchSchema,
  RuntimeCollectionSchema,
  RuntimeSchema,
  StudioLinkSchema,
  InvokerSchema,
  InvokerCollectionSchema,
  InvokerRunHistoryCollectionSchema,
  IssuedInvokerCredentialSchema,
} from '@ecochain/weaver-runtime-adapter-contracts';
import type {
  Conversation,
  ConversationTurn,
  ConversationTurnCollection,
  CreateConversationRequest,
  SubmitConversationTurnRequest,
  AgentTemplate, AgentTemplateVersion, AgentTemplatePage, AgentTemplateVersionPage,
  CreateAgentTemplateRequest, SaveAgentTemplateDraftRequest, CreateAgentTemplatePublicationRequest,
  DeploymentInvocationKey,
  BindDeploymentInvocationKeyRequest,
  CreateRunByInvocationKeyRequest,
  RuntimeAgentCatalog,
  CreateAgentPublicationRequest,
  DeploymentAdmission,
  AgentCollection,
  AgentDefinition,
  AgentVersion,
  AgentVersionCollection,
  CreateAgentRequest,
  CreateAgentVersionRequest,
  CreateDeploymentRequest,
  CreateRunRequest,
  Deployment,
  DeploymentCollection,
  DeploymentDetail,
  RunSummary,
  RunCollection,
  RunListQuery,
  ProblemDetail,
  Run,
  RunEventBatch,
  Runtime,
  RuntimeCollection,
  RuntimeRegistration,
  StudioLink,
  Invoker,
  InvokerCollection,
  InvokerRunHistoryCollection,
  CreateInvokerRequest,
  IssuedInvokerCredential,
} from './contracts';

type Fetcher = typeof fetch;
type ResponseSchema<T> = { parse(value: unknown): T };

export class PlatformApiError extends Error {
  constructor(
    readonly status: number,
    message: string,
    readonly problem?: ProblemDetail,
  ) {
    super(message);
    this.name = 'PlatformApiError';
  }
}

async function readError(response: Response): Promise<PlatformApiError> {
  try {
    const body: unknown = await response.json();
    const managed = PublicationProblemSchema.or(DeploymentAdmissionProblemSchema).or(AgentTemplateProblemSchema).safeParse(body);
    if (managed.success) return new PlatformApiError(response.status, managed.data.code, managed.data);
    const parsed = ProblemSchema.safeParse(body);
    if (!parsed.success) return new PlatformApiError(response.status, `Request failed (${response.status})`);
    const problem: ProblemDetail = parsed.data;
    return new PlatformApiError(response.status, problem.detail ?? problem.title, problem);
  } catch {
    return new PlatformApiError(response.status, `Request failed (${response.status})`);
  }
}

async function requestJson<T>(
  path: string,
  init: RequestInit,
  fetcher: Fetcher,
  schema: ResponseSchema<T>,
): Promise<T> {
  const response = await fetcher(path, {
    cache: 'no-store',
    ...init,
    headers: {
      accept: 'application/json',
      ...init.headers,
    },
  });
  if (!response.ok) throw await readError(response);
  return schema.parse(await response.json());
}

export interface PlatformClient {
  listAgentTemplates(cursor?: string, limit?: number): Promise<AgentTemplatePage>;
  getAgentTemplate(id: string): Promise<AgentTemplate>;
  createAgentTemplate(input: CreateAgentTemplateRequest, key: string): Promise<AgentTemplate>;
  saveAgentTemplateDraft(id: string, input: SaveAgentTemplateDraftRequest, key: string): Promise<AgentTemplate>;
  listAgentTemplateVersions(id: string, cursor?: string, limit?: number): Promise<AgentTemplateVersionPage>;
  getAgentTemplateVersion(id: string, versionId: string): Promise<AgentTemplateVersion>;
  publishAgentTemplate(id: string, input: CreateAgentTemplatePublicationRequest, key: string): Promise<AgentTemplateVersion>;
  getDeploymentInvocationKey(deploymentId: string): Promise<DeploymentInvocationKey>;
  bindDeploymentInvocationKey(deploymentId: string, input: BindDeploymentInvocationKeyRequest): Promise<DeploymentInvocationKey>;
  createRunByInvocationKey(invocationKey: string, input: CreateRunByInvocationKeyRequest, idempotencyKey: string): Promise<Run>;
  getAgentCatalog(runtimeId: string): Promise<RuntimeAgentCatalog>;
  publishAgentVersion(agentId: string, input: CreateAgentPublicationRequest, idempotencyKey: string): Promise<AgentVersion>;
  getDeploymentAdmission(deploymentId: string): Promise<DeploymentAdmission>;
  retryDeploymentAdmission(deploymentId: string): Promise<DeploymentAdmission>;
  getAgent(agentId: string): Promise<AgentDefinition>;
  getRuntime(runtimeId: string): Promise<Runtime>;
  getDeployment(deploymentId: string): Promise<DeploymentDetail>;
  getRunLineage(runId: string): Promise<RunSummary>;
  createConversation(input: CreateConversationRequest, key: string): Promise<Conversation>;
  getConversation(id: string): Promise<Conversation>;
  listConversationTurns(id: string): Promise<ConversationTurnCollection>;
  /**
   * 提交一轮消息，重试时通过原幂等键找回已受理的轮次
   * @param id 非空会话 UUID
   * @param input 轮次请求体，重试时须保持原内容
   * @param idempotencyKey 会话内的幂等键，长度为 1 至 255 个字符
   * @returns 已受理的轮次，包含请求标识和关联运行 ID
   * @throws 请求失败或响应不符合轮次契约时拒绝 Promise
   */
  submitConversationTurn(id: string, input: SubmitConversationTurnRequest, idempotencyKey: string): Promise<ConversationTurn>;
  closeConversation(id: string): Promise<Conversation>;
  listRuns(filters: RunListQuery): Promise<RunCollection>;
  listAgents(): Promise<AgentCollection>;
  createAgent(input: CreateAgentRequest): Promise<AgentDefinition>;
  listAgentVersions(agentId: string): Promise<AgentVersionCollection>;
  createAgentVersion(agentId: string, input: CreateAgentVersionRequest): Promise<AgentVersion>;
  listRuntimes(): Promise<RuntimeCollection>;
  registerRuntime(input: RuntimeRegistration): Promise<Runtime>;
  listDeployments(): Promise<DeploymentCollection>;
  createDeployment(input: CreateDeploymentRequest, idempotencyKey?: string): Promise<Deployment>;
  createRun(input: CreateRunRequest, idempotencyKey: string): Promise<Run>;
  getRun(runId: string): Promise<Run>;
  listRunEvents(runId: string, afterCursor?: number): Promise<RunEventBatch>;
  cancelRun(runId: string, reason: string): Promise<void>;
  getStudioLink(runId: string): Promise<StudioLink>;
  listInvokers(): Promise<InvokerCollection>;
  getInvoker(invokerId: string): Promise<Invoker>;
  createInvoker(input: CreateInvokerRequest): Promise<Invoker>;
  issueInvokerCredential(invokerId: string): Promise<IssuedInvokerCredential>;
  rotateInvokerCredential(invokerId: string): Promise<IssuedInvokerCredential>;
  renameInvoker(invokerId: string, input: CreateInvokerRequest): Promise<Invoker>;
  disableInvoker(invokerId: string): Promise<Invoker>;
  enableInvoker(invokerId: string): Promise<Invoker>;
  deleteInvoker(invokerId: string): Promise<void>;
  bindInvokerDeployment(invokerId: string, deploymentId: string): Promise<Invoker>;
  unbindInvokerDeployment(invokerId: string, deploymentId: string): Promise<Invoker>;
  listInvokerRuns(invokerId: string): Promise<InvokerRunHistoryCollection>;
}

/**
 * 创建按平台接口契约校验响应的客户端
 * @param fetcher 可选的请求实现，默认使用全局 fetch
 * @returns 供控制台调用的平台 API 客户端
 */
export function createPlatformClient(fetcher: Fetcher = fetch): PlatformClient {
  return {
    listAgentTemplates: (cursor, limit) => requestJson(`/api/v1/agent-templates${templatePageQuery(cursor, limit)}`, { method: 'GET' }, fetcher, AgentTemplatePageSchema),
    getAgentTemplate: (id) => requestJson(`/api/v1/agent-templates/${encodeURIComponent(id)}`, { method: 'GET' }, fetcher, AgentTemplateSchema),
    createAgentTemplate: (input, key) => requestJson('/api/v1/agent-templates', templateCommand(input, key), fetcher, AgentTemplateSchema),
    saveAgentTemplateDraft: (id, input, key) => requestJson(`/api/v1/agent-templates/${encodeURIComponent(id)}/draft`, { ...templateCommand(input, key), method: 'PUT' }, fetcher, AgentTemplateSchema),
    listAgentTemplateVersions: (id, cursor, limit) => requestJson(`/api/v1/agent-templates/${encodeURIComponent(id)}/versions${templatePageQuery(cursor, limit)}`, { method: 'GET' }, fetcher, AgentTemplateVersionPageSchema),
    getAgentTemplateVersion: (id, versionId) => requestJson(`/api/v1/agent-templates/${encodeURIComponent(id)}/versions/${encodeURIComponent(versionId)}`, { method: 'GET' }, fetcher, AgentTemplateVersionSchema),
    publishAgentTemplate: (id, input, key) => requestJson(`/api/v1/agent-templates/${encodeURIComponent(id)}/publications`, templateCommand(input, key), fetcher, AgentTemplateVersionSchema),
    getDeploymentInvocationKey: (id) => requestJson(`/api/v1/deployments/${encodeURIComponent(id)}/invocation-key`, { method: 'GET' }, fetcher, invocationBindingFor(id)),
    bindDeploymentInvocationKey: (id, input) => requestJson(`/api/v1/deployments/${encodeURIComponent(id)}/invocation-key`, { ...jsonPost(input), method: 'PUT' }, fetcher, invocationBindingFor(id, input.invocationKey)),
    createRunByInvocationKey: (key, input, idempotencyKey) => requestJson(`/api/v1/invocations/by-key/${encodeURIComponent(key)}/runs`, { ...jsonPost(input), headers: { 'content-type': 'application/json', 'Idempotency-Key': idempotencyKey } }, fetcher, RunSchema),
    getAgentCatalog: (id) => requestJson(`/api/v1/runtimes/${encodeURIComponent(id)}/agent-catalog`, { method: 'GET' }, fetcher, RuntimeAgentCatalogSchema),
    publishAgentVersion: (id, input, key) => requestJson(`/api/v1/agents/${encodeURIComponent(id)}/publications`, { ...jsonPost(input), headers: { 'content-type': 'application/json', 'Idempotency-Key': key } }, fetcher, AgentVersionSchema),
    getDeploymentAdmission: (id) => requestJson(`/api/v1/deployments/${encodeURIComponent(id)}/admission`, { method: 'GET' }, fetcher, DeploymentAdmissionSchema),
    retryDeploymentAdmission: (id) => requestJson(`/api/v1/deployments/${encodeURIComponent(id)}/admission/retry`, jsonPost({}), fetcher, DeploymentAdmissionSchema),
    getAgent: (id) => requestJson(`/api/v1/agents/${encodeURIComponent(id)}`, { method: 'GET' }, fetcher, AgentDefinitionSchema),
    getRuntime: (id) => requestJson(`/api/v1/runtimes/${encodeURIComponent(id)}`, { method: 'GET' }, fetcher, RuntimeSchema),
    getDeployment: (id) => requestJson(`/api/v1/deployments/${encodeURIComponent(id)}`, { method: 'GET' }, fetcher, DeploymentDetailSchema),
    getRunLineage: (id) => requestJson(`/api/v1/runs/${encodeURIComponent(id)}/lineage`, { method: 'GET' }, fetcher, RunSummarySchema),
    createConversation: (input, idempotencyKey) => requestJson('/api/v1/conversations', {
      ...jsonPost(input),
      headers: { 'content-type': 'application/json', 'Idempotency-Key': idempotencyKey },
    }, fetcher, ConversationSchema),
    getConversation: (id) => requestJson(
      `/api/v1/conversations/${encodeURIComponent(id)}`, { method: 'GET' }, fetcher, ConversationSchema),
    listConversationTurns: (id) => requestJson(
      `/api/v1/conversations/${encodeURIComponent(id)}/turns`, { method: 'GET' }, fetcher,
      ConversationTurnCollectionSchema),
    /** {@inheritDoc PlatformClient.submitConversationTurn} */
    submitConversationTurn: (id, input, idempotencyKey) => requestJson(
      `/api/v1/conversations/${encodeURIComponent(id)}/turns`,
      { ...jsonPost(input), headers: { 'content-type': 'application/json', 'Idempotency-Key': idempotencyKey } },
      // 202 返回轮次，若按完整 Run 校验会将已受理的消息误判为提交失败
      fetcher, ConversationTurnSchema),
    closeConversation: (id) => requestJson(
      `/api/v1/conversations/${encodeURIComponent(id)}/close`, { method: 'POST' }, fetcher, ConversationSchema),
    listRuns: (filters) => {
      const query = new URLSearchParams();
      for (const [key, value] of Object.entries(filters)) if (value !== undefined && value !== '') query.set(key, String(value));
      return requestJson(`/api/v1/runs?${query.toString()}`, { method: 'GET' }, fetcher, RunCollectionSchema);
    },
    listAgents: () => requestJson('/api/v1/agents', { method: 'GET' }, fetcher, AgentCollectionSchema),
    createAgent: (input) => requestJson('/api/v1/agents', jsonPost(input), fetcher, AgentDefinitionSchema),
    listAgentVersions: (agentId) => requestJson(
      `/api/v1/agents/${encodeURIComponent(agentId)}/versions`,
      { method: 'GET' },
      fetcher,
      AgentVersionCollectionSchema,
    ),
    createAgentVersion: (agentId, input) => requestJson(
      `/api/v1/agents/${encodeURIComponent(agentId)}/versions`,
      jsonPost(input),
      fetcher,
      AgentVersionSchema,
    ),
    listRuntimes: () => requestJson('/api/v1/runtimes', { method: 'GET' }, fetcher, RuntimeCollectionSchema),
    registerRuntime: (input) => requestJson(
      '/api/v1/runtimes',
      jsonPost(input),
      fetcher,
      RuntimeSchema,
    ),
    listDeployments: () => requestJson(
      '/api/v1/deployments', { method: 'GET' }, fetcher, DeploymentCollectionSchema,
    ),
    createDeployment: (input, key) => requestJson(
      '/api/v1/deployments', { ...jsonPost(input), ...(key ? { headers: { 'content-type': 'application/json', 'Idempotency-Key': key } } : {}) }, fetcher, DeploymentSchema,
    ),
    createRun: (input, idempotencyKey) => requestJson(`/api/v1/invocations/by-id/${encodeURIComponent(input.deploymentId)}/runs`, {
      ...jsonPost({ input: input.input }),
      headers: {
        'content-type': 'application/json',
        'Idempotency-Key': idempotencyKey,
      },
    }, fetcher, RunSchema),
    getRun: (runId) => requestJson(
      `/api/v1/runs/${encodeURIComponent(runId)}`, { method: 'GET' }, fetcher, RunSchema,
    ),
    listRunEvents: async (runId, afterCursor) => {
      const query = new URLSearchParams();
      if (afterCursor !== undefined) query.set('afterCursor', String(afterCursor));
      const suffix = query.size > 0 ? `?${query.toString()}` : '';
      return requestJson(
        `/api/v1/runs/${encodeURIComponent(runId)}/events${suffix}`,
        { method: 'GET' },
        fetcher,
        RunEventBatchSchema,
      );
    },
    cancelRun: async (runId, reason) => {
      const response = await fetcher(`/api/v1/runs/${encodeURIComponent(runId)}/cancel`, jsonPost({
        requestedAt: new Date().toISOString(),
        reason,
      }));
      if (!response.ok) throw await readError(response);
    },
    getStudioLink: (runId) => requestJson(
      `/api/v1/runs/${encodeURIComponent(runId)}/studio-link`,
      { method: 'GET' },
      fetcher,
      StudioLinkSchema,
    ),
    listInvokers: () => requestJson('/api/v1/invokers', { method: 'GET' }, fetcher, InvokerCollectionSchema),
    getInvoker: (id) => requestJson(`/api/v1/invokers/${encodeURIComponent(id)}`, { method: 'GET' }, fetcher, InvokerSchema),
    createInvoker: (input) => requestJson('/api/v1/invokers', jsonPost(input), fetcher, InvokerSchema),
    issueInvokerCredential: (id) => requestJson(`/api/v1/invokers/${encodeURIComponent(id)}/credentials`, { method: 'POST' }, fetcher, IssuedInvokerCredentialSchema),
    rotateInvokerCredential: (id) => requestJson(`/api/v1/invokers/${encodeURIComponent(id)}/credentials/rotate`, { method: 'POST' }, fetcher, IssuedInvokerCredentialSchema),
    renameInvoker: (id, input) => requestJson(`/api/v1/invokers/${encodeURIComponent(id)}`, { ...jsonPost(input), method: 'PUT' }, fetcher, InvokerSchema),
    disableInvoker: (id) => requestJson(`/api/v1/invokers/${encodeURIComponent(id)}/disable`, { method: 'POST' }, fetcher, InvokerSchema),
    enableInvoker: (id) => requestJson(`/api/v1/invokers/${encodeURIComponent(id)}/enable`, { method: 'POST' }, fetcher, InvokerSchema),
    deleteInvoker: async (id) => {
      const response = await fetcher(`/api/v1/invokers/${encodeURIComponent(id)}`, { method: 'DELETE' });
      if (!response.ok) throw await readError(response);
    },
    bindInvokerDeployment: (id, deploymentId) => requestJson(`/api/v1/invokers/${encodeURIComponent(id)}/deployments/${encodeURIComponent(deploymentId)}`, { method: 'PUT' }, fetcher, InvokerSchema),
    unbindInvokerDeployment: (id, deploymentId) => requestJson(`/api/v1/invokers/${encodeURIComponent(id)}/deployments/${encodeURIComponent(deploymentId)}`, { method: 'DELETE' }, fetcher, InvokerSchema),
    listInvokerRuns: (id) => requestJson(`/api/v1/invokers/${encodeURIComponent(id)}/runs`, { method: 'GET' }, fetcher, InvokerRunHistoryCollectionSchema),
  };
}

function jsonPost(body: unknown): RequestInit {
  return {
    body: JSON.stringify(body),
    headers: { 'content-type': 'application/json' },
    method: 'POST',
  };
}

function invocationBindingFor(deploymentId: string, expectedKey?: string): ResponseSchema<DeploymentInvocationKey> {
  return DeploymentInvocationKeySchema.refine((value) => value.deploymentId === deploymentId && (expectedKey === undefined || value.invocationKey === expectedKey), 'Unexpected Deployment binding identity');
}

export const platformClient = createPlatformClient();

function templatePageQuery(cursor?: string, limit?: number): string {
  const query = new URLSearchParams();
  if (cursor) query.set('cursor', cursor);
  if (limit !== undefined) query.set('limit', String(limit));
  return query.size ? `?${query.toString()}` : '';
}

function templateCommand(input: unknown, key: string): RequestInit {
  return { ...jsonPost(input), headers: { 'content-type': 'application/json', 'Idempotency-Key': key } };
}
