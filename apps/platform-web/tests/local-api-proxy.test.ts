import { createServer as createHttpServer } from 'node:http';
import { once } from 'node:events';
import { mkdtemp, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { createServer, preview } from 'vite';
import { describe, expect, it } from 'vitest';
import { localApiProxy } from '../local-api-proxy';

describe('local user identity proxy', () => {
  it('rejects non-loopback, credential-bearing and non-origin targets', () => {
    for (const target of ['https://example.com', 'http://localhost:8080', 'http://127.0.0.1/api', 'http://user:secret@127.0.0.1']) {
      expect(() => localApiProxy({ WEAVER_PLATFORM_API_TARGET: target })).toThrow('origin');
    }
  });

  it('rejects a host override that exposes the local identity proxy', async () => {
    const config = localApiProxy({ WEAVER_LOCAL_USER_TOKEN: 'proxy-test-user-only' });
    await expect(createServer({ ...config, configFile: false, server: { ...config.server, host: '0.0.0.0' } }))
      .rejects.toThrow('must bind to 127.0.0.1');
  });

  for (const mode of ['dev', 'preview'] as const) {
    it(`${mode} forwards only API requests with the server-owned user credential`, async () => {
      const received: { url: string | undefined; authorization: string | undefined }[] = [];
      const upstream = createHttpServer((request, response) => {
        received.push({ url: request.url, authorization: request.headers.authorization });
        response.writeHead(200, { 'content-type': 'application/json' });
        response.end('{}');
      }).listen(0, '127.0.0.1');
      await once(upstream, 'listening');
      const address = upstream.address();
      if (!address || typeof address === 'string') throw new Error('No upstream port');
      const config = localApiProxy({
        WEAVER_PLATFORM_API_TARGET: `http://127.0.0.1:${address.port}`,
        WEAVER_LOCAL_USER_TOKEN: 'proxy-test-user-only',
      });
      const output = await mkdtemp(join(tmpdir(), 'weaver-proxy-test-'));
      await writeFile(join(output, 'index.html'), '<main>Proxy fixture</main>');
      const options = { ...config, configFile: false as const, build: { outDir: output }, server: { ...config.server, port: 0 }, preview: { ...config.preview, port: 0 }, logLevel: 'silent' as const };
      const server = mode === 'dev' ? await createServer(options) : await preview(options);
      if ('listen' in server) await server.listen();
      const port = server.httpServer?.address();
      if (!port || typeof port === 'string') throw new Error('No proxy port');
      const origin = `http://127.0.0.1:${port.port}`;
      try {
        expect((await fetch(`${origin}/api/v1/agents`, { headers: { authorization: 'Bearer incoming-workload' } })).status).toBe(200);
        expect(received).toEqual([{ url: '/api/v1/agents', authorization: 'Bearer proxy-test-user-only' }]);
        await fetch(`${origin}/internal/v1/runs`);
        await fetch(`${origin}/runtime/v1/runs`);
        expect((await fetch(`${origin}/api/v1/agents`, { headers: { origin: 'https://outside.example' } })).status).toBe(403);
        expect((await fetch(`${origin}/api/%2finternal`)).status).toBe(403);
        expect(received).toHaveLength(1);
      } finally {
        await server.close();
        upstream.close();
        upstream.closeAllConnections();
        await rm(output, { recursive: true, force: true });
      }
    });
  }

  it('fails closed without the explicit local user token', async () => {
    const config = localApiProxy({});
    const server = await createServer({ ...config, configFile: false, server: { ...config.server, port: 0 }, logLevel: 'silent' });
    await server.listen();
    try {
      const address = server.httpServer?.address();
      if (!address || typeof address === 'string') throw new Error('No proxy port');
      const response = await fetch(`http://127.0.0.1:${address.port}/api/v1/agents`);
      expect(response.status).toBe(503);
      expect(await response.json()).toMatchObject({ title: 'Local user identity is not configured' });
    } finally { await server.close(); }
  });
});
