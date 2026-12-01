import { describe, expect, it, vi } from 'vitest';
import { createPlatformClient } from '../src/api/client';
import { published, template } from './template-fixtures';

describe('strict template client contract', () => {
  it('validates all response shapes, uses paging and encoded IDs, and preserves command identity', async () => {
    const responses = [{ items: [template], nextCursor: 'cursor/2' }, template, template, template, { items: [published], nextCursor: null }, published, published];
    const fetcher = vi.fn<typeof fetch>().mockImplementation(async () => new Response(JSON.stringify(responses.shift()), { status: 200 }));
    const client = createPlatformClient(fetcher);
    const request = { name: template.name, description: template.description, draft: template.draft };
    await expect(client.listAgentTemplates('cursor/1', 5)).resolves.toMatchObject({ nextCursor: 'cursor/2' });
    await client.getAgentTemplate('id/path');
    await client.createAgentTemplate(request, 'create-key');
    await client.saveAgentTemplateDraft('id/path', { ...request, expectedRevision: 1 }, 'save-key');
    await client.listAgentTemplateVersions('id/path', 'cursor/1', 5);
    await client.getAgentTemplateVersion('id/path', 'version/path');
    await client.publishAgentTemplate('id/path', { version: '1', expectedRevision: 1, runtimeId: published.runtimeId, catalogDigest: published.catalogDigest }, 'publish-key');
    expect(fetcher.mock.calls.map(([url]) => url)).toEqual(['/api/v1/agent-templates?cursor=cursor%2F1&limit=5', '/api/v1/agent-templates/id%2Fpath', '/api/v1/agent-templates', '/api/v1/agent-templates/id%2Fpath/draft', '/api/v1/agent-templates/id%2Fpath/versions?cursor=cursor%2F1&limit=5', '/api/v1/agent-templates/id%2Fpath/versions/version%2Fpath', '/api/v1/agent-templates/id%2Fpath/publications']);
    expect(fetcher.mock.calls[3]?.[1]).toMatchObject({ method: 'PUT', headers: { 'Idempotency-Key': 'save-key' }, body: JSON.stringify({ ...request, expectedRevision: 1 }) });
    expect(fetcher.mock.calls[6]?.[1]).toMatchObject({ method: 'POST', headers: { 'Idempotency-Key': 'publish-key' } });
  });
  it('rejects malformed responses and preserves typed safe problem codes', async () => {
    const fetcher = vi.fn<typeof fetch>().mockResolvedValueOnce(new Response(JSON.stringify({ ...template, unexpected: true }))).mockResolvedValueOnce(new Response(JSON.stringify({ type: 'about:blank', title: 'Conflict', status: 409, code: 'template-revision-conflict' }), { status: 409 }));
    const client = createPlatformClient(fetcher);
    await expect(client.getAgentTemplate(template.id)).rejects.toThrow();
    await expect(client.getAgentTemplate(template.id)).rejects.toMatchObject({ status: 409, message: 'template-revision-conflict' });
  });
});
