import { describe, expect, it } from 'vitest';
import {
  CreateManagedDeploymentRequestSchema,
  DeploymentDetailSchema,
  RemoteMcpServerSchema,
  RemoteMcpSlotSchema,
  RemoteMcpSlotsResponseSchema,
  SafeRemoteMcpServerProjectionSchema,
} from '../src/index.js';

const id = '00000000-0000-4000-8000-000000000001';
const policy = { policyId: 'fixture', policyVersion: 1, timeoutMs: 1000, maxOutputTokens: 128 };
const server = {
  id: 'metrics-report',
  transport: 'streamable-http' as const,
  url: 'https://mcp.example.internal/metrics-report',
  auth: {
    secretRef: 'weaver/mcp/metrics-report-token',
    headers: { 'X-Client-Id': 'metrics-work-efficiency' },
  },
  toolAllowlist: ['metrics.get_summary'],
};

describe('remote MCP contracts (weaver-000062)', () => {
  it('accepts sibling mcpServers on managed create and rejects stuffing into policy', () => {
    expect(CreateManagedDeploymentRequestSchema.safeParse({
      name: 'demo', agentVersionId: id, runtimeId: id, configuration: policy, mcpServers: [server],
    }).success).toBe(true);
    expect(CreateManagedDeploymentRequestSchema.safeParse({
      name: 'demo', agentVersionId: id, runtimeId: id, configuration: policy, mcpServers: [],
    }).success).toBe(true);
    expect(CreateManagedDeploymentRequestSchema.safeParse({
      name: 'demo', agentVersionId: id, runtimeId: id,
      configuration: { ...policy, mcpServers: [server] },
    }).success).toBe(false);
    expect(RemoteMcpServerSchema.safeParse({ ...server, transport: 'sse' }).success).toBe(false);
    expect(RemoteMcpServerSchema.safeParse({ ...server, toolAllowlist: [] }).success).toBe(true);
  });

  it('projects safe mcpServers with header names only (never values)', () => {
    const projection = {
      id: 'metrics-report',
      transport: 'streamable-http' as const,
      url: 'https://mcp.example.internal/metrics-report',
      auth: {
        secretRef: 'weaver/mcp/metrics-report-token',
        secretConfigured: true,
        headerNames: ['X-Client-Id'],
        headersConfigured: true,
      },
      toolAllowlist: ['metrics.get_summary'],
    };
    expect(SafeRemoteMcpServerProjectionSchema.safeParse(projection).success).toBe(true);
    // 含 header 值的旧投影形态必须被 schema 拒绝
    expect(SafeRemoteMcpServerProjectionSchema.safeParse({
      ...projection,
      auth: {
        secretRef: 'weaver/mcp/metrics-report-token',
        secretConfigured: true,
        headers: { 'X-Client-Id': 'metrics-work-efficiency' },
      },
    }).success).toBe(false);
    expect(DeploymentDetailSchema.safeParse({
      id, name: 'd', activeRevisionId: id, createdAt: '2026-10-16T00:00:00.000Z',
      agentId: id, agentName: 'a', agentVersionId: id, version: 'v1',
      runtimeId: id, runtimeName: 'r', revision: 1,
      configuration: { timeoutMs: 1000, maxOutputTokens: 128 },
      configurationRedacted: false,
      admissionSource: 'host-receipt',
      mcpServers: [projection],
    }).success).toBe(true);
  });

  it('accepts Extension remoteMcpSlots templates', () => {
    const slot = { id: 'metrics-report', transport: 'streamable-http' as const, required: true, description: 'report' };
    expect(RemoteMcpSlotSchema.safeParse(slot).success).toBe(true);
    expect(RemoteMcpSlotsResponseSchema.safeParse({
      agentVersionId: id, remoteMcpSlots: [slot],
    }).success).toBe(true);
  });

  it('accepts sibling mcpServers on RunSubmit and rejects stuffing into artifact', async () => {
    const { RunSubmitSchema } = await import('../src/generated/runtime-adapter.js');
    const base = {
      runId: id, deploymentRevisionId: id, agentVersionId: id,
      artifact: { uri: 'https://example/artifact', digest: `sha256:${'a'.repeat(64)}`, manifest: {} },
      input: { resourceId: 'wh-1' },
      callbackBaseUrl: 'https://platform.example/callbacks',
    };
    expect(RunSubmitSchema.safeParse({ ...base, mcpServers: [server] }).success).toBe(true);
    expect(RunSubmitSchema.safeParse({ ...base, mcpServers: [] }).success).toBe(true);
    // Platform dispatch carries runtimeId so callback X-Weaver-Runtime-Id matches the Run
    expect(RunSubmitSchema.safeParse({ ...base, runtimeId: id, mcpServers: [server] }).success).toBe(true);
    expect(RunSubmitSchema.safeParse({
      ...base,
      artifact: { ...base.artifact, manifest: { mcpServers: [server] } },
    }).success).toBe(true);
    expect(RunSubmitSchema.safeParse({
      ...base,
      mcpServers: [{ ...server, transport: 'sse' }],
    }).success).toBe(false);
  });

  it('MVP accepts http mcpServers.url with host on RunSubmit and RemoteMcpServer', async () => {
    const { RunSubmitSchema } = await import('../src/generated/runtime-adapter.js');
    const httpServer = {
      ...server,
      url: 'http://mcp.example.internal:30088/gateway/report/mcp',
    };
    expect(RemoteMcpServerSchema.safeParse(httpServer).success).toBe(true);
    const base = {
      runId: id, deploymentRevisionId: id, agentVersionId: id,
      artifact: { uri: 'https://example/artifact', digest: `sha256:${'a'.repeat(64)}`, manifest: {} },
      input: { resourceId: 'wh-1' },
      callbackBaseUrl: 'https://platform.example/callbacks',
    };
    expect(RunSubmitSchema.safeParse({ ...base, mcpServers: [httpServer] }).success).toBe(true);
    expect(RemoteMcpServerSchema.safeParse({ ...httpServer, url: 'ftp://x' }).success).toBe(false);
  });
});
