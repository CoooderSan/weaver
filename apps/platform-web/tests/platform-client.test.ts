import { describe, expect, it, vi } from 'vitest';
import { createPlatformClient, PlatformApiError } from '../src/api/client';

describe('Platform API client', () => {
  it('uses managed catalog/publication/admission paths and preserves typed problem codes', async () => {
    const fetcher = vi.fn<typeof fetch>().mockImplementation(async () => new Response(JSON.stringify({ type: 'urn:weaver:problem:publication-catalog-stale', title: 'Publication conflict', status: 409, code: 'publication-catalog-stale' }), { status: 409 }));
    const client = createPlatformClient(fetcher);
    const request = { version: '1.0.0', source: { kind: 'prebuilt' as const, runtimeId: 'runtime', artifactId: 'installed', catalogDigest: `sha256:${'a'.repeat(64)}` } };
    await expect(client.publishAgentVersion('agent/id', request, 'frozen-key')).rejects.toMatchObject({ status: 409, message: 'publication-catalog-stale', problem: { code: 'publication-catalog-stale' } });
    expect(fetcher).toHaveBeenLastCalledWith('/api/v1/agents/agent%2Fid/publications', expect.objectContaining({ method: 'POST', body: JSON.stringify(request), headers: expect.objectContaining({ 'Idempotency-Key': 'frozen-key' }) }));
    await expect(client.getAgentCatalog('runtime/id')).rejects.toBeInstanceOf(PlatformApiError);
    expect(fetcher).toHaveBeenLastCalledWith('/api/v1/runtimes/runtime%2Fid/agent-catalog', expect.objectContaining({ method: 'GET' }));
    await expect(client.getDeploymentAdmission('deployment/id')).rejects.toBeInstanceOf(PlatformApiError);
    expect(fetcher).toHaveBeenLastCalledWith('/api/v1/deployments/deployment%2Fid/admission', expect.objectContaining({ method: 'GET' }));
    await expect(client.retryDeploymentAdmission('deployment/id')).rejects.toBeInstanceOf(PlatformApiError);
    expect(fetcher).toHaveBeenLastCalledWith('/api/v1/deployments/deployment%2Fid/admission/retry', expect.objectContaining({ method: 'POST' }));
    await expect(client.createDeployment({ name: 'managed', agentVersionId: 'version', runtimeId: 'runtime', configuration: {} }, 'deployment-key')).rejects.toBeInstanceOf(PlatformApiError);
    expect(fetcher).toHaveBeenLastCalledWith('/api/v1/deployments', expect.objectContaining({ headers: expect.objectContaining({ 'Idempotency-Key': 'deployment-key' }) }));
  });

  it('rejects malformed managed responses rather than treating them as ready or published', async () => {
    const fetcher = vi.fn<typeof fetch>().mockImplementation(async () => new Response(JSON.stringify({ status: 'ready' }), { status: 200 }));
    await expect(createPlatformClient(fetcher).getDeploymentAdmission('id')).rejects.toThrow();
    await expect(createPlatformClient(fetcher).getAgentCatalog('id')).rejects.toThrow();
  });
  it('reads every resource collection through the published GET operations', async () => {
    const agentId = '4c34b0ae-820d-4d9e-8a72-e6de87aa57c2';
    const responses = [
      { items: [] },
      { items: [] },
      { items: [] },
      { items: [] },
    ];
    const fetcher = vi.fn<typeof fetch>().mockImplementation(async () => new Response(JSON.stringify(responses.shift()), { status: 200 }));
    const client = createPlatformClient(fetcher);

    await expect(client.listAgents()).resolves.toEqual({ items: [] });
    await expect(client.listAgentVersions(agentId)).resolves.toEqual({ items: [] });
    await expect(client.listRuntimes()).resolves.toEqual({ items: [] });
    await expect(client.listDeployments()).resolves.toEqual({ items: [] });

    expect(fetcher.mock.calls.map(([path, init]) => [path, init?.method])).toEqual([
      ['/api/v1/agents', 'GET'],
      [`/api/v1/agents/${agentId}/versions`, 'GET'],
      ['/api/v1/runtimes', 'GET'],
      ['/api/v1/deployments', 'GET'],
    ]);
  });

  it('rejects a malformed collection item at the generated schema boundary', async () => {
    const fetcher = vi.fn<typeof fetch>().mockResolvedValue(new Response(JSON.stringify({
      items: [{ id: 'not-a-uuid', name: 'bad', owner: 'team', createdAt: '2026-09-04T03:00:00Z' }],
    }), { status: 200 }));

    await expect(createPlatformClient(fetcher).listAgents()).rejects.toThrow();
  });

  it('submits a Run using the OpenAPI operation path and idempotency header', async () => {
    const response = {
      id: '4c34b0ae-820d-4d9e-8a72-e6de87aa57c2',
      deploymentRevisionId: '606c36a0-d105-4864-9382-70e5f0c276c8',
      agentVersionId: 'd98e3483-b4b1-4421-85a4-b31907aa1f5f',
      runtimeId: '67054022-b58d-4131-a9c6-6a6d927956f4',
      status: 'queued',
      input: { message: 'hello' },
      createdAt: '2026-09-04T03:00:00Z',
      updatedAt: '2026-09-04T03:00:00Z',
    } as const;
    const fetcher = vi.fn<typeof fetch>().mockResolvedValue(new Response(JSON.stringify(response), {
      headers: { 'content-type': 'application/json' },
      status: 201,
    }));
    const client = createPlatformClient(fetcher);

    await expect(client.createRun({
      deploymentId: 'e350a7a8-fc0d-4268-8abe-91d3b214190e',
      input: { message: 'hello' },
    }, 'request-42')).resolves.toEqual(response);

    expect(fetcher).toHaveBeenCalledOnce();
    expect(fetcher).toHaveBeenCalledWith('/api/v1/invocations/by-id/e350a7a8-fc0d-4268-8abe-91d3b214190e/runs', expect.objectContaining({
      method: 'POST',
      headers: expect.objectContaining({ 'Idempotency-Key': 'request-42' }),
      body: '{"input":{"message":"hello"}}',
    }));
  });

  it('keeps RFC problem details as a typed API error', async () => {
    const fetcher = vi.fn<typeof fetch>().mockResolvedValue(new Response(JSON.stringify({
      type: 'urn:weaver:problem:conflict',
      title: 'Idempotency conflict',
      status: 409,
      detail: 'The key was already used with a different request.',
    }), { status: 409 }));
    const client = createPlatformClient(fetcher);

    const error = await client.getRun('run-id').catch((reason: unknown) => reason);
    expect(error).toBeInstanceOf(PlatformApiError);
    expect(error).toMatchObject({ status: 409, message: 'The key was already used with a different request.' });
  });

  it('validates Runtime-owned event batches at the shared generated boundary', async () => {
    const fetcher = vi.fn<typeof fetch>().mockResolvedValue(new Response(JSON.stringify({
      events: [{
        runId: 'not-a-uuid',
        sessionId: 'session-1',
        cursor: 1,
        type: 'run.started',
        occurredAt: '2026-09-04T03:00:00Z',
        payload: {},
      }],
    }), { status: 200 }));

    await expect(createPlatformClient(fetcher).listRunEvents('run-id')).rejects.toThrow();
  });

  it('validates every Platform-owned response before exposing it to the UI', async () => {
    const invalidRun = {
      id: 'not-a-uuid',
      deploymentRevisionId: '606c36a0-d105-4864-9382-70e5f0c276c8',
      agentVersionId: 'd98e3483-b4b1-4421-85a4-b31907aa1f5f',
      runtimeId: '67054022-b58d-4131-a9c6-6a6d927956f4',
      status: 'queued',
      input: {},
      createdAt: '2026-09-04T03:00:00Z',
      updatedAt: '2026-09-04T03:00:00Z',
    };
    const fetcher = vi.fn<typeof fetch>().mockResolvedValue(new Response(JSON.stringify(invalidRun), {
      status: 200,
    }));

    await expect(createPlatformClient(fetcher).getRun('run-id')).rejects.toThrow();
  });

  it('rejects fabricated or unsupported Studio navigation responses', async () => {
    const fetcher = vi.fn<typeof fetch>().mockResolvedValue(new Response(JSON.stringify({
      available: true,
      url: 'https://studio.example/',
      sessionId: 'session-1',
      directNavigation: true,
    }), { status: 200 }));

    await expect(createPlatformClient(fetcher).getStudioLink('run-id')).rejects.toThrow();
  });
});
