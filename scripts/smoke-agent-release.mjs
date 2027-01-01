#!/usr/bin/env node
/** SDK → Java → Pi → extension + MCP, using only loopback services and a disposable PostgreSQL. */
/* global fetch, AbortSignal */
import assert from 'node:assert/strict';
import { execFileSync, execFile, spawn } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { chmod, mkdtemp, readdir, readFile, rm, stat, writeFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { performance } from 'node:perf_hooks';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { setInterval, clearInterval } from 'node:timers';
import { setTimeout as sleep } from 'node:timers/promises';
import { URL, fileURLToPath } from 'node:url';

const samples = Number(process.env.WEAVER_SMOKE_SAMPLES ?? 1);
assert.ok(Number.isInteger(samples) && samples >= 1 && samples <= 30, 'WEAVER_SMOKE_SAMPLES must be an integer from 1 to 30');

function percentiles(values) {
  const sorted = [...values].sort((a, b) => a - b);
  const rank = p => Math.round(sorted[Math.ceil(p * sorted.length) - 1]);
  return { count: sorted.length, p50: rank(0.50), p95: rank(0.95) };
}

const repo = fileURLToPath(new URL('../', import.meta.url));
const sdk = join(repo, 'packages/agent-release');
const host = join(repo, 'tools/pi-durable-host-admission');
const jar = resolve(process.env.WEAVER_SMOKE_API_JAR ?? join(repo, 'apps/platform-api/target/platform-api-0.1.0-SNAPSHOT.jar'));
const work = await mkdtemp(join(tmpdir(), 'release-smoke-'));
const servers = new Set();
const children = new Set();
const token = randomUUID();
const user = randomUUID();
const release = 'sha256:' + 'b'.repeat(64);
const compositionId = 'demo-composition';
const policyId = 'platform-default';
const local = { PATH: process.env.PATH, HOME: work, LANG: 'en_US.UTF-8' };
const mcpRuns = [];
const cold = process.env.WEAVER_SMOKE_CACHE === 'cold';
const firstChunks = new Map();
let downloads = 0;
let hostRssKiB = null;
let sampling;
function observeHost(child) {
  if (!['darwin', 'linux'].includes(process.platform)) return;
  let busy = false;
  sampling = setInterval(() => {
    if (busy || !child.pid || child.exitCode !== null) return;
    busy = true;
    execFile('ps', ['-o', 'rss=', '-p', String(child.pid)], { timeout: 1000 }, (err, value) => {
      busy = false;
      if (!err && Number(value) > 0) hostRssKiB = Math.max(hostRssKiB ?? 0, Number(value));
    });
  }, 100);
}
let container;
let api;
let failure;

async function listen(handle) {
  const server = createServer((req, res) => {
    Promise.resolve(handle(req, res)).catch(error => {
      failure = error;
      if (!res.headersSent) res.writeHead(500);
      res.end();
    });
  });
  servers.add(server);
  await new Promise((ok, fail) => server.once('error', fail).listen(0, '127.0.0.1', ok));
  return server;
}

const origin = server => 'http://127.0.0.1:' + server.address().port;
async function port() {
  const server = await listen(() => {});
  const number = server.address().port;
  await new Promise(ok => server.close(ok));
  servers.delete(server);
  return String(number);
}

function start(command, args, cwd, env) {
  const child = spawn(command, args, { cwd, env: { ...local, ...env }, stdio: ['ignore', 'inherit', 'inherit'] });
  children.add(child);
  if (cwd === host && !sampling) observeHost(child);
  child.once('error', err => { failure = err; });
  child.once('exit', code => {
    children.delete(child);
    failure ??= new Error(command + ' exited: ' + code);
  });
}

async function until(check, label) {
  const end = Date.now() + 90_000;
  while (Date.now() < end) {
    if (failure) throw failure;
    const result = await check();
    if (result) return result;
    await sleep(250);
  }
  throw new Error('Timeout: ' + label);
}

const docker = (...args) => execFileSync('docker', args, { encoding: 'utf8', timeout: 60_000 }).trim();

async function startApi() {
  const password = randomUUID();
  container = docker('run', '-d', '--rm', '-p', '127.0.0.1::5432', '-e', 'POSTGRES_USER=weaver',
    '-e', 'POSTGRES_PASSWORD=' + password, '-e', 'POSTGRES_DB=weaver', 'postgres:16');
  assert.match(container, /^[0-9a-f]{64}$/);
  const address = docker('port', container, '5432/tcp');
  assert.match(address, /^127\.0\.0\.1:\d+$/);
  await until(() => {
    try { return docker('exec', container, 'pg_isready', '-h', '127.0.0.1', '-U', 'weaver').includes('accepting'); }
    catch { return false; }
  }, 'postgres');
  const apiPort = await port();
  api = 'http://127.0.0.1:' + apiPort;
  start('java', ['-jar', jar, '--spring.profiles.active=local', '--server.address=127.0.0.1',
    '--server.port=' + apiPort, '--weaver.platform.admission.worker-enabled=true'], work, {
    WEAVER_DATABASE_URL: 'jdbc:postgresql://' + address + '/weaver', WEAVER_DATABASE_PASSWORD: password,
    WEAVER_LOCAL_USER_TOKEN: user, WEAVER_LOCAL_RUNTIME_TOKEN: token, WEAVER_LOCAL_PLATFORM_TOKEN: token,
    WEAVER_DISPATCHER_ENABLED: 'true', WEAVER_DISPATCHER_FIXED_DELAY: '100', WEAVER_PLATFORM_PUBLIC_BASE_URL: api,
  });
  await until(() => fetch(api + '/actuator/health').then(r => r.ok).catch(() => false), 'API');
  return 'postgresql://weaver:' + password + '@' + address + '/weaver';
}

async function call(method, path, body, key = randomUUID(), extra = {}) {
  const res = await fetch(api + '/api/v1' + path, { method, signal: AbortSignal.timeout(35_000),
    headers: { Authorization: 'Bearer ' + user, 'Content-Type': 'application/json', 'Idempotency-Key': key, ...extra },
    body: body ? JSON.stringify(body) : undefined });
  const text = await res.text();
  if (!res.ok) throw new Error(method + ' ' + path + ' returned ' + res.status + ' ' + text.slice(0, 180));
  return text ? JSON.parse(text) : {};
}

async function parse(req) {
  const chunks = [];
  for await (const data of req) chunks.push(data);
  return JSON.parse(Buffer.concat(chunks).toString());
}

async function mcp(req, res) {
  const { method, id } = await parse(req);
  if (method === 'tools/call') mcpRuns.push(req.headers['x-weaver-run-id']);
  const result = method === 'initialize'
    ? { protocolVersion: '2026-07-28', capabilities: { tools: {} }, serverInfo: { name: 'smoke', version: '1' } }
    : method === 'tools/list'
      ? { tools: [{ name: 'lookup', description: 'Return marker', inputSchema: { type: 'object' } }] }
      : method === 'tools/call' ? { content: [{ type: 'text', text: 'mcp-marker' }] } : {};
  res.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify({ jsonrpc: '2.0', id, result }));
}

async function model(req, res) {
  const { messages } = await parse(req);
  const results = messages.filter(m => m.role === 'tool');
  const chunk = (delta, finish_reason) => 'data: ' + JSON.stringify({
    id: 'smoke', object: 'chat.completion.chunk', created: 1, model: 'loopback-1',
    choices: [{ index: 0, delta, finish_reason }],
  }) + '\n\n';
  res.writeHead(200, { 'Content-Type': 'text/event-stream' });
  if (!results.length) {
    // The first model chunk carries a tool call. This is neither SSE delivery
    // time at the caller nor the first final-answer token.
    const id = JSON.stringify(messages).match(/sample-([0-9a-f-]{36})/)?.[1];
    assert.ok(id && !firstChunks.has(id), 'Missing or repeated sample marker');
    firstChunks.set(id, performance.now());
    const code = 'const color=await tools.color_count({text:"hello"});const marker=await tools.mcp__smoke__lookup({});return JSON.stringify({color,marker});';
    res.write(chunk({ role: 'assistant', tool_calls: [{ index: 0, id: 'call_' + randomUUID(), type: 'function',
      function: { name: 'codemode', arguments: JSON.stringify({ code }) } }] }, null));
    res.write(chunk({}, 'tool_calls'));
  } else {
    const output = JSON.stringify(results);
    assert.match(output, /mcp-marker/);
    const length = output.match(/patternLength[^0-9]{0,30}(\d+)/)?.[1];
    assert.ok(length, 'No extension evidence');
    res.write(chunk({ role: 'assistant', content: 'length=' + length }, null));
    res.write(chunk({}, 'stop'));
  }
  res.end('data: [DONE]\n\n');
}

async function main() {
  const artifacts = ['a', 'b'].map(id => JSON.parse(execFileSync(process.execPath,
    [join(sdk, 'bin/pack.mjs'), join(sdk, 'examples/agent-' + id), 'index.mjs', compositionId, join(work, 'artifacts')],
    { encoding: 'utf8', env: local })));
  const approvals = join(work, 'approved');
  await writeFile(approvals, artifacts.map(a => a.digest).join('\n'));
  const store = origin(await listen(async (req, res) => {
    if (!/^\/[a-f0-9]{64}\.json$/.test(req.url)) return res.writeHead(404).end();
    downloads++;
    const bytes = await readFile(join(work, 'artifacts', req.url.slice(1)));
    res.writeHead(200, { 'Content-Type': 'application/json' }).end(bytes);
  }));
  const mcpUrl = origin(await listen(mcp));
  const modelUrl = origin(await listen(model));
  const journal = await startApi();
  const hostPort = await port();
  const endpoint = 'http://127.0.0.1:' + hostPort;
  const { id: runtimeId } = await call('POST', '/runtimes', {
    name: 'release-smoke', adapterVersion: 'pi-durable-1.3.0', endpoint, capabilities: ['pi-runtime'],
    studio: { enabled: false, baseUrl: api, sessionDeepLink: 'none', navigationVersion: 'v1' },
  });
  const tools = ['color_count', 'mcp__smoke__lookup'];
  const hostEnv = {
    WEAVER_STORAGE_URL: journal,
    PORT: hostPort, WEAVER_BIND_HOST: '127.0.0.1', WEAVER_PLATFORM_TOKEN: token, WEAVER_PLATFORM_URL: api,
    WEAVER_RUNTIME_ID: runtimeId, WEAVER_MODEL_MODE: 'loopback', WEAVER_LOOPBACK_BASE_URL: modelUrl + '/v1',
    WEAVER_DATA_DIR: join(work, 'data'), WEAVER_RUNTIME_RELEASE_DIGEST: release, WEAVER_COMPOSITION_ID: compositionId,
    WEAVER_POLICY_ID: policyId, WEAVER_COMPOSITION_TOOLS: tools.join(','), WEAVER_MCP_SEND_RUN_ID: 'smoke=' + mcpUrl,
    WEAVER_ARTIFACT_BASE_URL: store + '/', WEAVER_ARTIFACT_APPROVALS: approvals,
    WEAVER_ARTIFACT_CACHE_DIR: join(work, 'cache'), WEAVER_ARTIFACT_IDLE_MS: cold ? '1' : '86400000',
  };
  start(process.execPath, ['src/host.mjs'], host, hostEnv);
  await until(async () => (await call('GET', '/runtimes')).items.some(r => r.id === runtimeId && r.health === 'healthy'), 'heartbeat');
  async function hostCatalog() {
    const response = await fetch(endpoint + '/runtime/v1/catalog',
      { headers: { Authorization: 'Bearer ' + token } });
    assert.equal(response.status, 200);
    return response.json();
  }
  const beforeCatalog = await hostCatalog();
  const { catalogDigest } = beforeCatalog;
  assert.ok(catalogDigest, 'missing catalog');
  assert.equal(beforeCatalog.compositions?.[0]?.runtimeReleaseDigest, release);
  const invoker = await call('POST', '/invokers', { subject: 'release-smoke' });
  const issued = await call('POST', '/invokers/' + invoker.id + '/credentials');
  const schema = { type: 'object', properties: {}, required: [], additionalProperties: false };
  const agent = await call('POST', '/agents', { name: 'color', description: 'Release test', owner: 'local-development' });
  const publish = (version, codeArtifact) => call('POST', '/agents/' + agent.id + '/publications', {
    version, source: { kind: 'declarative', runtimeId, compositionId, runtimeReleaseDigest: release, catalogDigest,
      definition: { prompt: 'Count color escapes.', tools, inputSchema: { ...schema, properties: { message: { type: 'string' } }, required: ['message'] }, outputSchema: schema, codeArtifact } },
  });
  await assert.rejects(publish('0.0.1', { ...artifacts[0], digest: 'sha256:' + 'a'.repeat(64) }), /returned 4\d\d/);
  const calls = [];
  for (const [index, artifact] of artifacts.entries()) {
    const pub = await publish('1.0.' + index, artifact);
    await call('PUT', '/agent-versions/' + pub.id + '/remote-mcp-slots', {
      remoteMcpSlots: [{ id: 'smoke', transport: 'streamable-http', description: 'Demo', required: true }],
    });
    const { size: packageBytes } = await stat(join(work, 'artifacts', artifact.digest.slice(7) + '.json'));
    const started = performance.now();
    const spec = {
      name: 'color-' + index, agentVersionId: pub.id, runtimeId,
      configuration: { policyId, policyVersion: 1, timeoutMs: 60000, maxOutputTokens: 1024 },
      mcpServers: [{ id: 'smoke', transport: 'streamable-http', url: mcpUrl, auth: { mode: 'none' }, toolAllowlist: ['lookup'] }],
    };
    if (index === 0) {
      const denied = await call('POST', '/deployments', { ...spec, name: 'empty-allowlist',
        mcpServers: [{ ...spec.mcpServers[0], toolAllowlist: [] }] });
      await until(async () => {
        const item = await call('GET', '/deployments/' + denied.id + '/admission');
        if (item.status === 'ready') throw new Error('missing MCP provider admitted');
        return item.status === 'rejected';
      }, 'missing MCP rejection');
    }
    const deployment = await call('POST', '/deployments', spec);
    await until(async () => {
      const item = await call('GET', '/deployments/' + deployment.id + '/admission');
      if (item.status === 'rejected') throw new Error('admission rejected');
      return item.status === 'ready';
    }, 'admission');
    const admissionMs = performance.now() - started;
    console.log(JSON.stringify({ digest: artifact.digest, packageBytes, admissionMs }));
    await call('PUT', '/invokers/' + invoker.id + '/deployments/' + deployment.id);
    calls.push({ deployment, index, artifact, admissionMs });
  }
  assert.equal(new Set(artifacts.map(a => a.digest)).size, 2);
  const results = [];
  const loads = [];
  const responseTimes = [];
  const initialDownloads = downloads;
  const ids = new Set();
  for (let sample = 1; sample <= samples; sample++) {
    if (cold) await sleep(100);
    await Promise.all(calls.map(async ({ deployment, index, artifact }) => {
      const key = randomUUID();
      const invoke = () => call('POST', '/invocations/by-id/' + deployment.id + '/runs?waitSeconds=20',
        { input: { message: 'sample-' + key } }, key, { 'X-Weaver-Invoker-Credential': issued.secret });
      const started = performance.now();
      const run = await invoke();
      const timeToResultMs = performance.now() - started;
      assert.ok(run.id && !ids.has(run.id), 'Expected a fresh Run for each sample');
      ids.add(run.id);
      assert.equal((await invoke()).id, run.id);
      if (failure) throw failure;
      assert.equal(run.status, 'succeeded');
      assert.equal(run.result.output, index ? 'length=158' : 'length=169');
      assert.deepEqual(mcpRuns.filter(id => id === run.id), [run.id]);
      const { events } = await call('GET', '/runs/' + run.id + '/events');
      const loaded = events.filter(e => e.type === 'agent.artifact.loaded');
      assert.equal(loaded.length, 1);
      const { digest, loadMs, cache } = loaded[0].payload;
      assert.equal(digest, artifact.digest);
      assert.ok(Number.isFinite(loadMs) && loadMs >= 0);
      assert.ok(Number.isInteger(cache.hits) && Number.isInteger(cache.misses));
      const firstMs = firstChunks.get(key) - started;
      assert.ok(firstMs >= 0 && firstMs <= timeToResultMs);
      responseTimes.push(firstMs);
      results.push(timeToResultMs);
      loads.push(loadMs);
      console.log(JSON.stringify({ sample, runId: run.id, digest, output: run.result.output, status: run.status,
        firstMs, timeToResultMs, loadMs, cacheSnapshot: cache }));
    }));
  }
  // A fresh replica must acknowledge a completed Run without replaying cursor zero.
  const replayId = [...ids][0];
  const metadata = join(work, 'data', 'runs', replayId + '.json');
  const readMeta = async () => JSON.parse(await readFile(metadata, 'utf8'));
  await until(async () => (await readMeta()).resultSent, 'terminal acknowledgement');
  const meta = await readMeta();
  const replicaPort = await port();
  const replica = 'http://127.0.0.1:' + replicaPort;
  const drainToken = randomUUID();
  start(process.execPath, ['src/host.mjs'], host, { ...hostEnv, PORT: replicaPort,
    RUNTIME_DRAIN_TOKEN: drainToken, WEAVER_DATA_DIR: join(work, 'replica'),
    WEAVER_ARTIFACT_CACHE_DIR: join(work, 'replica-cache') });
  await until(() => fetch(replica + '/health').then(r => r.ok).catch(() => false), 'replica');
  const replay = await fetch(replica + '/runtime/v1/runs', { method: 'POST',
    headers: { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' },
    body: JSON.stringify({ ...meta, conversationId: undefined, runtimeId, artifact: { digest: meta.artifactDigest,
      uri: 'weaver-agent-data:' + meta.artifactDigest, manifest: {} } }) });
  assert.equal(replay.status, 202);
  assert.equal((await replay.json()).executionId, 'pi-durable-' + replayId);
  const drain = await fetch(replica + '/runtime/v1/rollout-drain', { method: 'POST',
    headers: { Authorization: 'Bearer ' + drainToken, 'Content-Type': 'application/json' },
    body: JSON.stringify({ runtimeId, owner: randomUUID(), action: 'hold' }) });
  assert.equal((await drain.json()).busy, false);
  assert.equal(mcpRuns.length, samples * calls.length);
  assert.equal(downloads - initialDownloads, cold ? samples * calls.length : 0);
  const afterCatalog = await hostCatalog();
  assert.equal(afterCatalog.catalogDigest, beforeCatalog.catalogDigest);
  assert.equal(afterCatalog.compositions?.[0]?.runtimeReleaseDigest, release);
  assert.equal((afterCatalog.prebuiltAgents ?? []).length, (beforeCatalog.prebuiltAgents ?? []).length);
  const runtimes = await call('GET', '/runtimes');
  assert.equal(runtimes.items.filter(item => item.id === runtimeId && item.health === 'healthy').length, 1);
  assert.equal(firstChunks.size, ids.size);
  console.log(JSON.stringify({ samplesPerDeployment: samples,
    coldDeploymentToReadyMs: percentiles(calls.map(c => c.admissionMs)),
    cacheMode: cold ? 'cold' : 'warm', runDownloads: downloads - initialDownloads, sampledPeakHostRssKiB: hostRssKiB,
    firstModelChunkMs: percentiles(responseTimes), runTimeToResultMs: percentiles(results), artifactLoadMs: percentiles(loads) }));
}

async function cleanup() {
  clearInterval(sampling);
  for (const child of children) child.kill('SIGTERM');
  for (const server of servers) { server.close(); server.closeAllConnections(); }
  for (let i = 0; i < 30 && children.size; i++) await sleep(100);
  for (const child of children) child.kill('SIGKILL');
  if (container) docker('stop', '--time', '2', container);
  async function writable(dir) {
    await chmod(dir, 0o700);
    for (const item of await readdir(dir, { withFileTypes: true })) {
      if (item.isDirectory()) await writable(join(dir, item.name));
    }
  }
  await writable(work);
  await rm(work, { recursive: true });
}

for (const sig of ['SIGINT', 'SIGTERM']) process.once(sig, () => { failure = new Error(sig); });
try { await main(); } finally { await cleanup(); }
