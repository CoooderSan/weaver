import { describe, expect, it, vi } from 'vitest';
import { createPlatformClient } from '../src/api/client';

describe('Generated Platform read client', () => {
  it('encodes cursor and filter values without introducing extra query parameters', async () => {
    const fetcher = vi.fn<typeof fetch>().mockResolvedValue(new Response(JSON.stringify({ items: [], nextCursor: null })));
    const client = createPlatformClient(fetcher);
    await expect(client.listRuns({ status: 'failed', limit: 10, cursor: 'opaque&status=running', createdAfter: '2026-09-05T00:00:00Z' })).resolves.toEqual({ items: [], nextCursor: null });
    const [path, init] = fetcher.mock.calls[0]!;
    const url = new URL(String(path), 'http://platform.test');
    expect(url.pathname).toBe('/api/v1/runs');
    expect(url.searchParams.getAll('status')).toEqual(['failed']);
    expect(url.searchParams.get('cursor')).toBe('opaque&status=running');
    expect(url.searchParams.get('createdAfter')).toBe('2026-09-05T00:00:00Z');
    expect(init).toMatchObject({ method: 'GET', cache: 'no-store' });
  });

  it('validates all additive read responses instead of accepting arbitrary projections', async () => {
    const fetcher = vi.fn<typeof fetch>().mockImplementation(async () => new Response(JSON.stringify({ id: 'wrong', configuration: { token: 'not-a-real-secret' } })));
    const client = createPlatformClient(fetcher);
    await expect(client.getAgent('agent')).rejects.toThrow();
    await expect(client.getRuntime('runtime')).rejects.toThrow();
    await expect(client.getDeployment('deployment')).rejects.toThrow();
    await expect(client.getRunLineage('run')).rejects.toThrow();
    await expect(client.listRuns({})).rejects.toThrow();
    expect(fetcher.mock.calls.map(([path]) => path)).toEqual(['/api/v1/agents/agent', '/api/v1/runtimes/runtime', '/api/v1/deployments/deployment', '/api/v1/runs/run/lineage', '/api/v1/runs?']);
  });
});
