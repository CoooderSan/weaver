import { describe, expect, it, vi } from 'vitest';
import { createPlatformClient } from '../src/api/client';

const deploymentId = '00000000-0000-4000-8000-000000000001';
const run = { id: deploymentId, deploymentRevisionId: deploymentId, agentVersionId: deploymentId, runtimeId: deploymentId, status: 'queued', input: null, sessionId: null, createdAt: '2026-09-06T00:00:00Z', updatedAt: '2026-09-06T00:00:00Z' };

describe('Deployment invocation client', () => {
  it('uses generated binding and Run responses, exact route/method/body, and shared operation key', async () => {
    const values = [{ deploymentId, invocationKey: null }, { deploymentId, invocationKey: 'report-test' }, run, run];
    const fetcher = vi.fn<typeof fetch>().mockImplementation(async () => new Response(JSON.stringify(values.shift())));
    const client = createPlatformClient(fetcher);
    await expect(client.getDeploymentInvocationKey(deploymentId)).resolves.toEqual({ deploymentId, invocationKey: null });
    await expect(client.bindDeploymentInvocationKey(deploymentId, { invocationKey: 'report-test' })).resolves.toEqual({ deploymentId, invocationKey: 'report-test' });
    expect(fetcher.mock.calls[1]).toEqual([`/api/v1/deployments/${deploymentId}/invocation-key`, expect.objectContaining({ method: 'PUT', body: '{"invocationKey":"report-test"}' })]);
    await expect(client.createRunByInvocationKey('report-test', { input: null }, 'same-operation')).resolves.toEqual(run);
    expect(fetcher.mock.calls[2]).toEqual(['/api/v1/invocations/by-key/report-test/runs', expect.objectContaining({ method: 'POST', body: '{"input":null}', headers: expect.objectContaining({ 'Idempotency-Key': 'same-operation' }) })]);
    await expect(client.createRun({ deploymentId, input: null }, 'same-operation')).resolves.toEqual(run);
    expect(fetcher.mock.calls[3]?.[0]).toBe(`/api/v1/invocations/by-id/${deploymentId}/runs`);
    expect(fetcher.mock.calls[3]?.[1]).toEqual(expect.objectContaining({ method: 'POST', body: '{"input":null}' }));
  });

  it('fails closed for malformed/wrong-identity binding responses and escapes path segments', async () => {
    const fetcher = vi.fn<typeof fetch>().mockImplementation(async () => new Response(JSON.stringify({ deploymentId, invocationKey: 'report-test' })));
    await expect(createPlatformClient(fetcher).getDeploymentInvocationKey('other/id')).rejects.toThrow();
    expect(fetcher.mock.calls[0]?.[0]).toBe('/api/v1/deployments/other%2Fid/invocation-key');
    fetcher.mockImplementation(async () => new Response(JSON.stringify({ deploymentId, invocationKey: null, credential: 'never-expose' })));
    await expect(createPlatformClient(fetcher).getDeploymentInvocationKey(deploymentId)).rejects.toThrow();
    await expect(createPlatformClient(fetcher).createRunByInvocationKey('invalid/key', { input: {} }, 'operation')).rejects.toThrow();
    expect(fetcher.mock.calls.at(-1)?.[0]).toBe('/api/v1/invocations/by-key/invalid%2Fkey/runs');
  });

  it('does not treat a PUT response for another key or null as successful binding', async () => {
    for (const invocationKey of [null, 'unexpected-key']) {
      const fetcher = vi.fn<typeof fetch>().mockResolvedValue(new Response(JSON.stringify({ deploymentId, invocationKey })));
      await expect(createPlatformClient(fetcher).bindDeploymentInvocationKey(deploymentId, { invocationKey: 'intended-key' })).rejects.toThrow();
    }
  });
});
