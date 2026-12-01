import { readFile } from 'node:fs/promises';
import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';
import { parse as parseYaml } from 'yaml';

describe('business event stream contracts', () => {
  it('documents SSE on the existing run and conversation event GETs without new paths', async () => {
    const api = parseYaml(await readFile(resolve(import.meta.dirname, '../../../contracts/platform/openapi.yaml'), 'utf8')) as {
      paths: Record<string, {
        get?: {
          parameters?: Array<{ name: string; in?: string }>;
          responses?: Record<string, { content?: Record<string, unknown> }>;
        };
      }>;
    };
    const run = api.paths['/api/v1/runs/{runId}/events']?.get;
    expect(run?.parameters).toContainEqual(expect.objectContaining({ name: 'afterCursor', in: 'query' }));
    expect(run?.parameters).toContainEqual(expect.objectContaining({ name: 'Last-Event-ID', in: 'header' }));
    expect(run?.responses?.['200']?.content?.['application/json']).toBeDefined();
    expect(run?.responses?.['200']?.content?.['text/event-stream']).toBeDefined();

    const conversation = api.paths['/api/v1/conversations/{conversationId}/events']?.get;
    expect(conversation?.parameters).toContainEqual(expect.objectContaining({ name: 'afterCursor', in: 'query' }));
    expect(conversation?.parameters).toContainEqual(expect.objectContaining({ name: 'Last-Event-ID', in: 'header' }));
    expect(conversation?.responses?.['200']?.content?.['application/json']).toBeDefined();
    expect(conversation?.responses?.['200']?.content?.['text/event-stream']).toBeDefined();

    expect(api.paths['/api/v1/runs/{runId}/events:stream']).toBeUndefined();
    expect(api.paths['/api/v1/conversations/{conversationId}/events:stream']).toBeUndefined();
  });
});
