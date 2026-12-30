/** Local-only DSH 0.2.2-rc.5 client and synthetic Messages endpoint for #68. */
import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { mkdtemp, writeFile } from 'node:fs/promises';
import { join } from 'node:path';
import { promisify } from 'node:util';

export const adapterVersion = 'dsh-headless-0.2.2-rc.5';
export const prompt = 'Answer the test marker.';
export const input = 'weaver-probe-' + randomUUID();
export const answer = 'result-' + randomUUID();
export const calls = [];
export const cancelInput = 'cancel-' + randomUUID();
export const blocked = new Set();

export async function messages(req, res) {
  if (req.method !== 'POST' || req.url !== '/v1/messages') return res.writeHead(404).end();
  let body = '';
  for await (const chunk of req) body += chunk;
  const request = JSON.parse(body);
  const seen = JSON.stringify(request.messages);
  if (seen.includes(cancelInput)) {
    blocked.add(res);
    res.once('close', () => blocked.delete(res));
    return;
  }
  calls.push({ input: seen.includes(input), prompt: seen.includes(prompt) });
  const message = { type: 'message', id: 'msg_' + randomUUID(), model: request.model, role: 'assistant',
    content: [], stop_reason: null, stop_sequence: null, usage: { input_tokens: 4, output_tokens: 0 } };
  res.writeHead(200, { 'Content-Type': 'text/event-stream' });
  function event(type, data = {}) {
    res.write('event: ' + type + '\ndata: ' + JSON.stringify({ type, ...data }) + '\n\n');
  }
  event('message_start', { message });
  event('content_block_start', { index: 0, content_block: { type: 'text', text: '' } });
  event('content_block_delta', { index: 0, delta: { type: 'text_delta', text: answer } });
  event('content_block_stop', { index: 0 });
  event('message_delta', { delta: { stop_reason: 'end_turn', stop_sequence: null }, usage: { output_tokens: 1 } });
  event('message_stop');
  res.end();
}

export async function runDsh(binary, work, model, instructions, text, signal) {
  assert.equal(instructions, prompt);
  assert([input, cancelInput].includes(text));
  const cwd = await mkdtemp(join(work, 'dsh-'));
  const patch = join(cwd, 'probe.yml');
  assert.match(model, /^http:\/\/127\.0\.0\.1:\d+$/);
  await writeFile(patch, '- id: llm-deepseek\n  config:\n    baseURL: ' + model + '/v1\n');
  const env = { PATH: process.env.PATH, HOME: cwd, DSH_HOME: join(cwd, '.dsh'), TMPDIR: cwd,
    DEEPSEEK_API_KEY: 'sk-local-synthetic-only', DEEPSEEK_BASE_URL: model + '/v1', LANG: 'en_US.UTF-8' };
  const opts = { env, cwd, timeout: 30000, signal, killSignal: 'SIGKILL' };
  const guard = '(version 1)(allow default)(deny network-outbound)(allow network-outbound (remote ip "localhost:*"))';
  const command = process.platform === 'darwin' ? '/usr/bin/sandbox-exec' : binary;
  const prefix = process.platform === 'darwin' ? ['-p', guard, binary] : [];
  const exec = args => promisify(execFile)(command, [...prefix, ...args], opts);
  assert.equal((await exec(['--version'])).stdout.trim(), '0.2.2-rc.5');
  const { stdout } = await exec(['headless', '--patch', patch, '--json', '--', instructions + '\n' + text]);
  const final = stdout.trim().split('\n').map(line => JSON.parse(line)).at(-1);
  assert.equal(final.type, 'final');
  assert.equal(final.reason?.kind, 'completed');
  return final.text;
}
