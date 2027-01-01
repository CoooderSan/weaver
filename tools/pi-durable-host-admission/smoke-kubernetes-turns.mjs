// Node 22+, kubectl. Use only with your disposable single-replica kind fixture.
// Set WEAVER_LOCAL_USER_TOKEN and forward the platform API to localhost.
// Deployment host needs metadata.labels.weaver83-disposable="true".
// Supply the published source.definition.codeArtifact.digest for each agent.
// node smoke-kubernetes-turns.mjs --restart-disposable --kubeconfig /absolute/path \
//   --context kind-NAME --namespace w83 --api http://127.0.0.1:8080 \
//   --a UUID --digest-a sha256:HEX --b UUID --digest-b sha256:HEX
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { isAbsolute } from 'node:path';
import { setTimeout as sleep } from 'node:timers/promises';
import { parseArgs } from 'node:util';
import {
  assertEmptyCacheHost, artifactLoad, assertColdLoad, assertWarmLoad,
} from './smoke-kubernetes-turns-assert.mjs';

const { values: args } = parseArgs({ options: {
  ...Object.fromEntries('kubeconfig context namespace api a b digest-a digest-b'.split(' ')
    .map(key => [key, { type: 'string' }])),
  'restart-disposable': { type: 'boolean' },
} });
assert(args['restart-disposable'], 'Explicit --restart-disposable required');
assert(isAbsolute(args.kubeconfig ?? ''), 'Provide an absolute --kubeconfig');
assert.match(args.context, /^kind-[a-z0-9-]+$/);
assert.equal(args.namespace, 'w83');
assert.match(args.api, /^http:\/\/127\.0\.0\.1:\d+$/);
const token = process.env.WEAVER_LOCAL_USER_TOKEN;
assert(token, 'Missing WEAVER_LOCAL_USER_TOKEN');
const agents = ['a', 'b'].map((key, index) => {
  const deploymentId = args[key], digest = args['digest-' + key];
  assert.match(deploymentId, /^[a-f\d]{8}(-[a-f\d]{4}){3}-[a-f\d]{12}$/i);
  assert.match(digest, /^sha256:[a-f\d]{64}$/);
  return { deploymentId, digest, length: index ? 158 : 169 };
});
assert.notEqual(args.a.toLowerCase(), args.b.toLowerCase());
assert.notEqual(agents[0].digest, agents[1].digest);

function kube(...command) {
  return execFileSync('kubectl', ['--kubeconfig', args.kubeconfig, '--context', args.context,
    '--namespace', args.namespace, ...command], { encoding: 'utf8', timeout: 135000 });
}
const config = JSON.parse(kube('config', 'view', '--minify', '-o', 'json'));
assert.equal(config.contexts[0].context.cluster, args.context);
assert.match(config.clusters[0].cluster.server, /^https:\/\/127\.0\.0\.1:\d+$/);
assert(!config.clusters[0].cluster['proxy-url']);

function snapshot() {
  kube('rollout', 'status', 'deployment/host', '--timeout=120s');
  const get = kind => JSON.parse(kube('get', kind, '-o', 'json'));
  const host = get('deployment/host');
  assertEmptyCacheHost(host);
  const ownedBy = ids => resource => resource.metadata.ownerReferences?.some(
    ref => ref.controller && ids.includes(ref.uid));
  const sets = get('replicasets').items.filter(ownedBy([host.metadata.uid]));
  const pods = get('pods').items.filter(ownedBy(sets.map(set => set.metadata.uid)))
    .filter(pod => !pod.metadata.deletionTimestamp);
  assert.equal(pods.length, 1);
  assert(pods[0].status.conditions.some(c => c.type === 'Ready' && c.status === 'True'));
  return { host, uid: pods[0].metadata.uid };
}

async function api(path, body) {
  const response = await fetch(args.api + '/api/v1/' + path, {
    method: body ? 'POST' : 'GET', redirect: 'error', signal: AbortSignal.timeout(15000),
    headers: { Authorization: 'Bearer ' + token, Accept: 'application/json',
      'Content-Type': 'application/json', 'Idempotency-Key': randomUUID() },
    body: JSON.stringify(body),
  });
  assert(response.ok, path + ' HTTP ' + response.status);
  return response.json();
}

async function turn(agent, seq, podUid) {
  const path = 'conversations/' + agent.id + '/turns';
  const submitted = await api(path, { input: { message: seq === 1 ? 'FIRST-83' : 'SECOND-83' } });
  assert.equal(submitted.seq, seq);
  assert.equal(submitted.conversationId, agent.id);
  const { runId } = submitted;
  assert(runId);
  const deadline = Date.now() + 120000;
  for (;;) {
    const turn = (await api(path)).items.find(item => item.runId === runId);
    assert(turn, 'Missing turn for ' + runId);
    if (turn.state === 'DONE') break;
    assert(['QUEUED', 'RUNNING'].includes(turn.state), runId + ' ' + turn.state);
    assert(Date.now() < deadline, 'Timed out waiting for ' + runId);
    await sleep(500);
  }
  const run = await api('runs/' + runId);
  assert.equal(run.status, 'succeeded');
  assert.equal(run.result.output, 'previous=true, regex=' + agent.length);
  const { events } = await api('runs/' + runId + '/events');
  const payload = artifactLoad(events, agent.digest);
  if (seq < 3) assertColdLoad(payload);
  else assertWarmLoad(payload);
  console.log({
    conversation: agent.id, runId, seq, output: run.result.output, digest: agent.digest,
    cache: payload.cache, pod: podUid,
  });
}

const before = snapshot();
for (const agent of agents) {
  const conversation = await api('conversations', { deploymentId: agent.deploymentId });
  assert.equal(conversation.deploymentId, agent.deploymentId);
  agent.id = conversation.id;
  await turn(agent, 1, before.uid);
}
// Atomic preconditions prevent restarting a replacement or unmarked deployment.
const annotations = before.host.spec.template.metadata.annotations ?? {};
kube('patch', 'deployment/host', '--type=json', '-p', JSON.stringify([
  { op: 'test', path: '/metadata/uid', value: before.host.metadata.uid },
  { op: 'test', path: '/metadata/labels/weaver83-disposable', value: 'true' },
  { op: 'test', path: '/metadata/generation', value: before.host.metadata.generation },
  { op: 'add', path: '/spec/template/metadata/annotations',
    value: { ...annotations, 'kubectl.kubernetes.io/restartedAt': new Date().toISOString() } },
]));
const after = snapshot();
assert.equal(after.host.metadata.uid, before.host.metadata.uid);
assert.notEqual(before.uid, after.uid);
console.log({ previousPod: before.uid, newPod: after.uid });
for (const agent of agents) await turn(agent, 2, after.uid);
assert.equal(snapshot().uid, after.uid);
for (const agent of agents) await turn(agent, 3, after.uid);
assert.equal(snapshot().uid, after.uid);
