/* global URL, fetch, AbortSignal, AbortController */
/** Disposable, tool-free DSH host. Only accepts this process's generated test case. */
import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { mkdtemp, rm } from 'node:fs/promises';
import { createServer } from 'node:http';
import { tmpdir } from 'node:os';
import { isAbsolute, join } from 'node:path';
import { setTimeout as sleep } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';
import { digestOf, admittedAgent } from '../pi-durable-host-admission/src/agent.mjs';
import { launchPi } from './pi-pair.mjs';
import { startHeartbeat } from '../pi-durable-host-admission/src/heartbeat.mjs';
import { adapterVersion, answer, blocked, calls, cancelInput, input, messages, prompt, runDsh } from './probe.mjs';

const binary = process.env.WEAVER_DSH_BIN;
assert(binary && isAbsolute(binary), 'Set WEAVER_DSH_BIN to the absolute DSH CLI executable');
const jar = fileURLToPath(new URL('../../apps/platform-api/target/platform-api-0.1.0-SNAPSHOT.jar', import.meta.url));
const home = await mkdtemp(join(tmpdir(), 'weaver-dsh-'));
const user = randomUUID(), token = randomUUID(), lineage = randomUUID();
const compositionId = 'dsh-probe', policyId = 'probe-policy';
const release = digestOf({ adapterVersion, compositionId });
const capabilities = ['dsh-probe'];
const receipts = new Map(), runs = new Map(), servers = [];
let pi, api, runtimeId, model, container, java, stopHeartbeat, failure;
const docker = (...args) => execFileSync('docker', args, { encoding: 'utf8', timeout: 60000 }).trim();
const origin = s => 'http://127.0.0.1:' + s.address().port;
const send = (r, status, body) => r.writeHead(status, { 'content-type': 'application/json' }).end(JSON.stringify(body));
const auth = secret => ({ authorization: 'Bearer ' + secret, 'content-type': 'application/json' });

async function listen(handler) {
  const server = createServer((req, res) => handler(req, res).catch(err => {
    failure = err;
    if (!res.headersSent) res.writeHead(500);
    res.end();
  }));
  await new Promise((ok, bad) => server.once('error', bad).listen(0, '127.0.0.1', ok));
  servers.push(server);
  return server;
}

async function until(check) {
  const end = Date.now() + 90000;
  while (Date.now() < end) {
    if (failure) throw failure;
    const result = await check();
    if (result) return result;
    await sleep(200);
  }
  throw Error('Timed out waiting for test services');
}

async function call(path, body, method = body === undefined ? 'GET' : 'POST', extra = {}) {
  const response = await fetch(api + path, { method, body: JSON.stringify(body), redirect: 'error',
    headers: { ...auth(user), 'idempotency-key': randomUUID(), ...extra }, signal: AbortSignal.timeout(40000) });
  const result = await response.text();
  assert(response.ok, path + ' HTTP ' + response.status + ' ' + result.slice(0, 160));
  return result ? JSON.parse(result) : {};
}

async function launchPlatform() {
  const password = randomUUID();
  container = docker('run', '--rm', '-d', '-p', '127.0.0.1::5432', '-e', 'POSTGRES_USER=weaver',
    '-e', 'POSTGRES_DB=weaver', '-e', 'POSTGRES_PASSWORD=' + password, 'postgres:16');
  assert.match(container, /^[0-9a-f]{64}$/);
  const address = docker('port', container, '5432/tcp');
  assert.match(address, /^127\.0\.0\.1:\d+$/);
  await until(() => {
    try { return docker('exec', container, 'pg_isready', '-U', 'weaver').includes('accepting'); }
    catch { return false; }
  });
  const server = await listen(async () => {});
  const port = server.address().port;
  api = origin(server);
  await new Promise(ok => server.close(ok));
  java = spawn('java', ['-jar', jar, '--spring.profiles.active=local', '--server.address=127.0.0.1',
    '--server.port=' + port, '--weaver.platform.admission.worker-enabled=true',
    '--weaver.platform.dsh-probe.enabled=true'], { cwd: home, stdio: ['ignore', 'inherit', 'inherit'],
    env: { PATH: process.env.PATH, HOME: home, LANG: 'en_US.UTF-8',
      WEAVER_DATABASE_URL: 'jdbc:postgresql://' + address + '/weaver', WEAVER_DATABASE_PASSWORD: password,
      WEAVER_LOCAL_USER_TOKEN: user, WEAVER_LOCAL_RUNTIME_TOKEN: token, WEAVER_LOCAL_PLATFORM_TOKEN: token,
      WEAVER_DISPATCHER_ENABLED: 'true', WEAVER_DISPATCHER_FIXED_DELAY: '100', WEAVER_PLATFORM_PUBLIC_BASE_URL: api } });
  java.on('error', e => { failure = e; });
  java.on('exit', () => { failure ??= Error('Platform stopped'); });
  await until(() => fetch(api + '/actuator/health').then(r => r.ok).catch(() => false));
}

function catalog() {
  const data = { schemaVersion: 1, runtimeId, hostStateLineageId: lineage,
    compositions: [{ compositionId, runtimeReleaseDigest: release, publicationMode: 'declarative',
      tools: [], requiredTools: [], policies: [{ policyId, policyVersion: 1, timeoutMs: 60000, maxOutputTokens: 1024 }] }],
    prebuiltAgents: [] };
  return { ...data, catalogDigest: digestOf(data) };
}

async function execute(runId, sessionId, agent, text, controller) {
  const callback = (kind, body) => call('/internal/v1/runs/' + runId + '/' + kind, body, 'POST',
    { ...auth(token), 'x-weaver-runtime-id': runtimeId });
  const signal = controller.signal;
  let output;
  try {
    output = await runDsh(binary, home, model, agent.prompt, text, signal);
    assert.equal(output, answer);
  } catch (error) {
    if (!signal.aborted) throw error;
  }
  const outcome = signal.aborted ? 'cancelled' : 'succeeded';
  const completedAt = new Date().toISOString();
  await callback('events', { events: ['run.started', signal.aborted ? 'run.cancelled' : 'run.completed'].map((type, cursor) => ({
    runId, sessionId, type, cursor, occurredAt: completedAt, payload: { harness: adapterVersion },
  })) });
  await callback('result', { runId, sessionId, outcome, completedAt, summary: 'DSH probe ' + outcome,
    output, artifacts: [] });
}

async function handle(req, res) {
  if (req.headers.authorization !== 'Bearer ' + token) return send(res, 401, {});
  if (req.url === '/runtime/v1/catalog') return send(res, 200, catalog());
  if (req.method === 'GET' && req.url.startsWith('/runtime/v1/admission/')) {
    const receipt = receipts.get(req.url.split('/').at(-1));
    return send(res, receipt ? 200 : 404, receipt ?? {});
  }
  if (req.method !== 'POST') return send(res, 404, {});
  let text = '';
  for await (const chunk of req) {
    text += chunk;
    if (text.length > 65536) return send(res, 413, {});
  }
  const body = JSON.parse(text);
  const cancel = req.url.match(/^\/runtime\/v1\/runs\/([a-f0-9-]+)\/cancel$/);
  if (cancel && runs.has(cancel[1])) {
    runs.get(cancel[1]).abort();
    return send(res, 202, { runId: cancel[1] });
  }
  if (body.runtimeId !== runtimeId) return send(res, 422, {});
  const { deploymentRevisionId, artifact, runId } = body;
  if (req.url === '/runtime/v1/admission') {
    const { artifactDocumentCanonical, expectedHostStateLineageId, ...rest } = body;
    const doc = JSON.parse(artifactDocumentCanonical);
    if (expectedHostStateLineageId !== lineage || body.runtimeReleaseDigest !== release ||
        doc.compositionId !== compositionId || doc.prompt !== prompt || doc.tools.length || doc.codeArtifact ||
        digestOf(doc) !== artifact.digest) return send(res, 422, {});
    const receipt = { ...rest, hostStateLineageId: lineage, admittedAt: new Date().toISOString() };
    receipts.set(deploymentRevisionId, receipt);
    return send(res, 200, receipt);
  }
  if (req.url !== '/runtime/v1/runs') return send(res, 404, {});
  const receipt = receipts.get(deploymentRevisionId);
  if (!receipt || receipt.artifact.digest !== artifact.digest || receipt.agentVersionId !== body.agentVersionId ||
      ![input, cancelInput].includes(body.input?.message) || body.mcpServers?.length || body.conversationId) return send(res, 422, {});
  const agent = admittedAgent(body.agent.documentCanonical, artifact.digest);
  const sessionId = 'dsh-' + runId;
  if (!runs.has(runId)) {
    const controller = new AbortController();
    runs.set(runId, controller);
    execute(runId, sessionId, agent, body.input.message, controller).catch(e => { failure = e; });
  }
  send(res, 202, { runId, sessionId, executionId: sessionId, acceptedAt: new Date().toISOString() });
}

async function main() {
  await launchPlatform();
  model = origin(await listen(messages));
  const endpoint = origin(await listen(handle));
  runtimeId = (await call('/api/v1/runtimes', { name: 'dsh-probe', adapterVersion, capabilities, endpoint,
    studio: { enabled: false, baseUrl: api, sessionDeepLink: 'none', navigationVersion: 'v1' } })).id;
  stopHeartbeat = startHeartbeat({ platformUrl: api, token, runtimeId, runtimeInstanceId: randomUUID(),
    adapterVersion, capabilities, health: 'healthy', environment: {} });
  await until(async () => (await call('/api/v1/runtimes')).items.some(r => r.id === runtimeId && r.health === 'healthy'));
  const agent = await call('/api/v1/agents', { name: 'dsh-agent', description: 'Fixture', owner: 'smoke' });
  const schema = { type: 'object', properties: {}, required: [], additionalProperties: false };
  const definition = { prompt, tools: [], outputSchema: schema,
    inputSchema: { ...schema, properties: { message: { type: 'string' } }, required: ['message'] } };
  const publish = overrides => call('/api/v1/agents/' + agent.id + '/publications', {
    version: '1.0.0', source: { kind: 'declarative', runtimeId, compositionId, runtimeReleaseDigest: release,
      catalogDigest: catalog().catalogDigest, definition: { ...definition, ...overrides } },
  });
  for (const capability of ['unsupported_tool', 'mcp__sample__lookup', 'skill_search', 'structured_output']) {
    await assert.rejects(publish({ tools: [capability] }), /HTTP 422/);
  }
  await assert.rejects(publish({ codeArtifact: { format: 'weaver-node-v1', digest: digestOf('sample'),
    manifestDigest: digestOf('manifest'), harness: 'pi-durable', harnessVersion: '1.3.0',
    platform: process.platform + '-' + process.arch, nodeVersion: process.versions.node,
    nodeModuleAbi: process.versions.modules } }), /HTTP 422/);
  assert.equal(runs.size, 0);
  const pub = await publish({});
  const deployment = await call('/api/v1/deployments', { name: 'dsh-deployment', runtimeId,
    agentVersionId: pub.id, configuration: { policyId, policyVersion: 1, timeoutMs: 60000, maxOutputTokens: 1024 } });
  await until(async () => (await call('/api/v1/deployments/' + deployment.id + '/admission')).status === 'ready');
  const invoker = await call('/api/v1/invokers', { subject: 'smoke' });
  const issued = await call('/api/v1/invokers/' + invoker.id + '/credentials', undefined, 'POST');
  pi = await launchPi({ api, token, home, call, listen, until, origin, agentId: agent.id, definition, policyId });
  for (const target of [pi.deployment, deployment]) {
    await call('/api/v1/invokers/' + invoker.id + '/deployments/' + target.id, undefined, 'PUT');
  }
  async function verify(runId, target) {
    await until(async () => ['failed', 'succeeded'].includes((await call('/api/v1/runs/' + runId)).status));
    const r = await call('/api/v1/runs/' + runId);
    assert.equal(r.status, 'succeeded');
    assert.equal(r.result.output, answer);
    assert.equal(r.deploymentRevisionId, target.activeRevisionId);
    const { events } = await call('/api/v1/runs/' + runId + '/events');
    assert(events.some(e => e.type === 'run.completed'));
    return events;
  }
  async function select(target) {
    const key = randomUUID();
    const invoke = () => call('/api/v1/invocations/by-id/' + target.id + '/runs', { input: { message: input } },
      'POST', { 'x-weaver-invoker-credential': issued.secret, 'idempotency-key': key });
    const run = await invoke();
    const events = await verify(run.id, target);
    assert.equal((await invoke()).id, run.id);
    if (target === deployment) assert(events.some(e => e.payload.harness === adapterVersion));
    return run.id;
  }
  const original = await call('/api/v1/conversations', { deploymentId: pi.deployment.id });
  const turn = async seq => {
    const t = await call('/api/v1/conversations/' + original.id + '/turns', { input: { message: input } });
    assert.equal(t.seq, seq);
    assert.equal(t.conversationId, original.id);
    await verify(t.runId, pi.deployment);
  };
  const firstPi = await select(pi.deployment);
  await turn(1);
  const dsh = await select(deployment);
  assert.equal(runs.size, 1);
  assert(calls.some(c => c.input && c.prompt));
  await turn(2);
  assert(pi.requests.at(-1).some(m => m.role === 'assistant' && JSON.stringify(m).includes(answer)));
  const rollbackPi = await select(pi.deployment);
  assert.notEqual(firstPi, rollbackPi);
  assert.equal(pi.requests.length, 4);
  console.log({ firstPi, dsh, rollbackPi, continuedConversation: original.id });
  const second = await call('/api/v1/invocations/by-id/' + deployment.id + '/runs',
    { input: { message: cancelInput } }, 'POST', { 'x-weaver-invoker-credential': issued.secret });
  await until(() => blocked.size > 0);
  await call('/api/v1/runs/' + second.id + '/cancel', { reason: 'probe', requestedAt: new Date().toISOString() });
  await until(async () => !blocked.size && (await call('/api/v1/runs/' + second.id)).status === 'cancelled');
  assert.equal(runs.size, 2);
  console.log({ adapterVersion, runId: dsh, status: 'succeeded', modelRequests: calls.length, replay: true, cancelled: true });
}

try { await main(); }
finally {
  stopHeartbeat?.();
  await pi?.stop();
  for (const controller of runs.values()) controller.abort();
  for (const server of servers) { server.close(); server.closeAllConnections(); }
  java?.kill('SIGTERM');
  if (container) docker('stop', '--time', '2', container);
  await rm(home, { recursive: true, force: true });
}
