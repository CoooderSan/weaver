import type { ProxyOptions, UserConfig } from 'vite';

/** Local development identity stays in the Node server, never the browser bundle. */
export function localApiProxy(environment: Readonly<Record<string, string | undefined>>): UserConfig {
  const target = new URL(environment.WEAVER_PLATFORM_API_TARGET ?? 'http://127.0.0.1:8080');
  if (target.protocol !== 'http:' || target.hostname !== '127.0.0.1'
    || target.username || target.password || target.pathname !== '/' || target.search || target.hash) {
    throw new Error('WEAVER_PLATFORM_API_TARGET must be an http://127.0.0.1:<port> origin');
  }
  const token = environment.WEAVER_LOCAL_USER_TOKEN?.trim();
  if (token && /[\r\n]/u.test(token)) throw new Error('WEAVER_LOCAL_USER_TOKEN must be a single line');
  const invoker = environment.WEAVER_LOCAL_INVOKER_CREDENTIAL?.trim();
  if (invoker && /[\r\n]/u.test(invoker)) throw new Error('WEAVER_LOCAL_INVOKER_CREDENTIAL must be a single line');
  const proxy: Record<string, ProxyOptions> = {
    '^/api/': {
      target: target.origin,
      followRedirects: false,
      bypass(request, response) {
        if (response === undefined) return false;
        const path = request.url ?? '';
        const origin = request.headers.origin;
        if (path.includes('%') || !new URL(path, target).pathname.startsWith('/api/')
          || (origin !== undefined && origin !== `http://${request.headers.host}`)) {
          response.writeHead(403).end();
          return path;
        }
        if (!token) {
          response.writeHead(503, { 'content-type': 'application/problem+json' });
          response.end(JSON.stringify({ type: 'about:blank', title: 'Local user identity is not configured', status: 503 }));
          return path;
        }
      },
      configure(server) {
        server.on('proxyReq', (request) => {
          request.setHeader('authorization', `Bearer ${token}`);
          // 控制台仍走管理 Bearer；外部调用凭证只在 Node 代理注入，不进浏览器包
          if (invoker) {
            request.setHeader('X-Weaver-Invoker-Credential', invoker);
          }
        });
      },
    },
  };
  return {
    server: { host: '127.0.0.1', port: 4173, proxy },
    preview: { host: '127.0.0.1', port: 4173, proxy },
    plugins: [{
      name: 'weaver-local-proxy-loopback-only',
      configResolved(config) {
        if (config.command === 'serve'
          && (config.server.host !== '127.0.0.1' || config.preview.host !== '127.0.0.1')) {
          throw new Error('The local user identity proxy must bind to 127.0.0.1');
        }
      },
    }],
  };
}
