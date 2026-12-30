// Run "node fixture.mjs" alongside the disposable host in the same pod.
// Mount packed <sha256 hex>.json artifacts at /blobs. Configure the mock
// OpenAI-compatible base URL as http://127.0.0.1:19291/v1 and the artifact
// base URL as http://127.0.0.1:19291/. Synthetic smoke inputs only.
import { randomUUID } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import http from 'node:http';
import { isMainThread } from 'node:worker_threads';

async function handle(req, res) {
  if (req.method === 'GET' && /^\/[a-f0-9]{64}\.json$/.test(req.url)) {
    const bytes = await readFile('/blobs' + req.url);
    res.writeHead(200, { 'Content-Type': 'application/json' });
    return res.end(bytes);
  }
  if (req.method !== 'POST') return res.writeHead(404).end();
  let body = '';
  req.setEncoding('utf8');
  for await (const chunk of req) {
    body += chunk;
    if (body.length > 1048576) return res.writeHead(413).end();
  }
  const { messages } = JSON.parse(body) ?? {};
  if (!Array.isArray(messages) || !messages.at(-1)?.role) return res.writeHead(400).end();
  const previous = JSON.stringify(messages).includes('FIRST-83');
  const last = messages.at(-1);
  const length = JSON.stringify(last).match(/patternLength[^0-9]{0,40}(\d+)/)?.[1] ?? 'missing';
  const result = last.role === 'tool';
  const delta = result
    ? { role: 'assistant', content: 'previous=' + previous + ', regex=' + length }
    : { role: 'assistant', tool_calls: [{
      id: randomUUID(), index: 0, type: 'function',
      function: { name: 'codemode', arguments: JSON.stringify({
        code: 'return JSON.stringify({color:await tools.color_count({text:"Hello"})})',
      }) },
    }] };
  res.writeHead(200, { 'Content-Type': 'text/event-stream' });
  for (const [part, finish] of [[delta, null], [{}, result ? 'stop' : 'tool_calls']]) {
    const event = { id: 'smoke', object: 'chat.completion.chunk', model: 'loopback-1',
      created: 1, choices: [{ index: 0, delta: part, finish_reason: finish }] };
    res.write('data: ' + JSON.stringify(event) + '\n\n');
  }
  res.end('data: [DONE]\n\n');
}

if (isMainThread) {
  http.createServer({ requestTimeout: 15000 }, (req, res) => {
    handle(req, res).catch(error => {
      if (res.headersSent) return res.destroy();
      res.writeHead(error instanceof SyntaxError ? 400 : error.code === 'ENOENT' ? 404 : 500).end();
    });
  }).listen(19291, '127.0.0.1');
}
