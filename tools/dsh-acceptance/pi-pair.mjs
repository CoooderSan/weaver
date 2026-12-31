/* global URL, fetch, AbortSignal */
/** Two explicit Deployment IDs. The Pi half uses the actual Host with its loopback model provider. */
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { setTimeout as sleep } from 'node:timers/promises';
import { digestOf } from '../pi-durable-host-admission/src/agent.mjs';
import { answer, input, prompt } from './probe.mjs';

export async function launchPi({ api, token, home, call, listen, until, origin, agentId, definition, policyId }) {
  const requests = [];
  const server = await listen(async (req, res) => {
    assert.equal(req.url, '/v1/chat/completions');
    let body = '';
    for await (const chunk of req) body += chunk;
    const { messages } = JSON.parse(body);
    assert(JSON.stringify(messages).includes(prompt));
    assert(JSON.stringify(messages).includes(input));
    requests.push(messages);
    res.writeHead(200, { 'content-type': 'text/event-stream' });
    for (const [delta, finish] of [[{ role: 'assistant', content: answer }, null], [{}, 'stop']]) {
      res.write('data: ' + JSON.stringify({ id: randomUUID(), object: 'chat.completion.chunk', model: 'loopback-1',
        created: 1, choices: [{ index: 0, delta, finish_reason: finish }] }) + '\n\n');
    }
    res.end('data: [DONE]\n\n');
  });
  const probe = await listen(async () => {});
  const endpoint = origin(probe);
  const port = probe.address().port;
  await new Promise(ok => probe.close(ok));
  const adapterVersion = 'pi-durable-1.3.0';
  const compositionId = 'pi-probe';
  const release = digestOf({ adapterVersion, compositionId });
  const { id: runtimeId } = await call('/api/v1/runtimes', { name: 'pi-probe', adapterVersion,
    endpoint, capabilities: ['pi-runtime'], studio: { enabled: false, baseUrl: api,
      sessionDeepLink: 'none', navigationVersion: 'v1' } });
  const host = fileURLToPath(new URL('../pi-durable-host-admission/src/host.mjs', import.meta.url));
  const child = spawn(process.execPath, [host], { cwd: home, stdio: ['ignore', 'inherit', 'inherit'],
    env: { HOME: home, PATH: process.env.PATH, PORT: String(port), WEAVER_BIND_HOST: '127.0.0.1',
      WEAVER_DATA_DIR: join(home, 'pi'), WEAVER_PLATFORM_TOKEN: token, WEAVER_PLATFORM_URL: api,
      WEAVER_RUNTIME_ID: runtimeId, WEAVER_MODEL_MODE: 'loopback', WEAVER_LOOPBACK_BASE_URL: origin(server) + '/v1',
      WEAVER_RUNTIME_RELEASE_DIGEST: release, WEAVER_COMPOSITION_ID: compositionId, WEAVER_POLICY_ID: policyId } });
  async function stop() {
    child.kill('SIGTERM');
    for (let i = 0; i < 30 && child.exitCode == null; i++) await sleep(100);
    if (child.exitCode == null) child.kill('SIGKILL');
  }
  try {
    await until(async () => {
      assert.equal(child.exitCode, null, 'Pi Host failed to start');
      return (await call('/api/v1/runtimes')).items.some(r => r.id === runtimeId && r.health === 'healthy');
    });
    const response = await fetch(endpoint + '/runtime/v1/catalog', {
      headers: { authorization: 'Bearer ' + token }, redirect: 'error', signal: AbortSignal.timeout(5000) });
    assert(response.ok);
    const { catalogDigest } = await response.json();
    const pub = await call('/api/v1/agents/' + agentId + '/publications', {
      version: '1.0.1', source: { kind: 'declarative', runtimeId, compositionId,
        runtimeReleaseDigest: release, catalogDigest, definition } });
    const deployment = await call('/api/v1/deployments', { name: 'pi-deployment', runtimeId, agentVersionId: pub.id,
      configuration: { policyId, policyVersion: 1, timeoutMs: 60000, maxOutputTokens: 1024 } });
    await until(async () => (await call('/api/v1/deployments/' + deployment.id + '/admission')).status === 'ready');
    return { deployment, requests, stop };
  } catch (error) {
    await stop();
    throw error;
  }
}
