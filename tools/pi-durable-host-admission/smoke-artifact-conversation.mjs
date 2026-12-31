/**
 * Two real Pi Hosts, shared PostgreSQL, independent empty caches. Model,
 * artifact store, callbacks and admission receipt store run only on loopback.
 * Run with --docker (disposable PostgreSQL) or an explicit loopback WEAVER_TEST_PG_URL.
 */
import assert from "node:assert/strict";
import { execFileSync, spawn } from "node:child_process";
import { randomUUID } from "node:crypto";
import { once } from "node:events";
import { chmod, mkdir, mkdtemp, readdir, rename, rm, writeFile } from "node:fs/promises";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { setTimeout as sleep } from "node:timers/promises";
import { fileURLToPath, URL } from "node:url";
import pg from "pg";
import { packCodeArtifact } from "../../packages/agent-release/lib/index.js";
import { canonicalJson, digestOf } from "./src/agent.mjs";

const compositionId = "fixture/v1";
const runtimeReleaseDigest = "sha256:" + "1".repeat(64);
const source = fileURLToPath(new URL("../../packages/agent-release/examples/agent-a", import.meta.url));
const { bytes, codeArtifact } = await packCodeArtifact({
  sourceRoot: source, rootPackage: source, entrypoint: "index.mjs", compositionId,
  lockfile: join(source, "pnpm-lock.yaml"), workspacePackages: [{ directory: source, include: ["package.json", "index.mjs"] }],
});
const doc = { schemaVersion: 1, kind: "agent-data", runtimeReleaseDigest, compositionId, codeArtifact,
  prompt: "Count colors", tools: ["color_count"], inputSchema: { type: "object" }, outputSchema: { type: "object" } };
const binding = {
  deploymentRevisionId: randomUUID(), agentVersionId: randomUUID(), runtimeId: randomUUID(),
  artifact: { uri: "weaver-agent-data:" + digestOf(doc), digest: digestOf(doc),
    manifest: { schemaVersion: 1, kind: doc.kind, runtimeReleaseDigest, compositionId } },
};
const sourceB = join(source, "../agent-b");
const versionB = await packCodeArtifact({
  sourceRoot: sourceB, rootPackage: sourceB, entrypoint: "index.mjs", compositionId,
  lockfile: join(sourceB, "pnpm-lock.yaml"), workspacePackages: [{ directory: sourceB, include: ["package.json", "index.mjs"] }],
});
const docB = { ...doc, codeArtifact: versionB.codeArtifact };
const bindingB = { ...binding, deploymentRevisionId: randomUUID(), agentVersionId: randomUUID(),
  artifact: { ...binding.artifact, digest: digestOf(docB), uri: "weaver-agent-data:" + digestOf(docB) } };
let receiptB;
const conversationId = randomUUID();
const hostStateLineageId = randomUUID();
const token = randomUUID();
const drainToken = randomUUID();
const records = { downloads: 0, hydrations: 0, models: [], callbacks: [] };
let blockedModel;
let receipt;
const legacyRevision = randomUUID();
let legacyStatus = 404;
let receiptFailure = "unavailable";
let getReceiptStatus = 200;
let artifactStatus = 200;
let blockedDownload;
const platform = createServer(async (req, res) => {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const body = chunks.length ? JSON.parse(Buffer.concat(chunks)) : {};
  const send = data => res.writeHead(200, { "content-type": "application/json" }).end(JSON.stringify(data));
  if (req.url === "/" + codeArtifact.digest.slice(7) + ".json") {
    records.downloads++;
    await blockedDownload;
    if (artifactStatus !== 200) return res.writeHead(artifactStatus).end();
    return res.writeHead(200).end(bytes);
  }
  if (req.url === "/" + versionB.codeArtifact.digest.slice(7) + ".json") return res.writeHead(200).end(versionB.bytes);
  if (req.url.endsWith("/admission-receipts/" + bindingB.deploymentRevisionId)) {
    if (req.method === "POST") receiptB ??= body;
    return receiptB ? send(receiptB) : res.writeHead(404).end();
  }
  if (req.url.endsWith("/host-lineage")) return send({ hostStateLineageId });
  if (req.url.endsWith("/admission-receipts/" + legacyRevision)) return res.writeHead(legacyStatus).end();
  if (req.url.endsWith("/admission-receipts/" + binding.deploymentRevisionId)) {
    if (req.method === "POST") {
      if (receiptFailure === "unavailable") return res.writeHead(503).end();
      if (receiptFailure === "invalid") return send({ receiptCanonical: "{}" });
      receipt ??= body;
    } else {
      if (getReceiptStatus !== 200) return res.writeHead(getReceiptStatus).end();
      if (!receipt) return res.writeHead(404).end();
      records.hydrations++;
    }
    return send(receipt);
  }
  if (req.url.endsWith("/chat/completions")) {
    const { messages } = body;
    res.writeHead(200, { "content-type": "text/event-stream" });
    res.write(": stream open\n\n");
    records.models.push(messages);
    await blockedModel;
    const hasResult = messages.at(-1).role === "tool";
    const delta = hasResult ? { role: "assistant", content: "verified" } : {
      role: "assistant", tool_calls: [{ index: 0, id: "call" + records.models.length, type: "function",
        function: { name: "color_count", arguments: JSON.stringify({ text: "\u001b[31mred\u001b[0m" }) } }],
    };
    for (const choice of [{ delta, finish_reason: null }, { delta: {}, finish_reason: hasResult ? "stop" : "tool_calls" }]) {
      res.write("data: " + JSON.stringify({ id: "1", object: "chat.completion.chunk", created: 1,
        model: "loopback-1", choices: [{ index: 0, ...choice }] }) + "\n\n");
    }
    return res.end("data: [DONE]\n\n");
  }
  records.callbacks.push(body);
  res.writeHead(204).end();
});
const docker = (...args) => execFileSync("docker", args, { encoding: "utf8", timeout: 30_000 }).trim();
const name = "artifact_" + randomUUID().replaceAll("-", "");
const root = await mkdtemp(join(tmpdir(), "weaver-artifact-"));
const approvals = join(root, "approved");
const children = new Set();
let container;
let admin;
let created = false;
async function clean(dir) {
  await chmod(dir, 0o700);
  for (const entry of await readdir(dir, { withFileTypes: true })) {
    if (entry.isDirectory()) await clean(join(dir, entry.name));
  }
}
async function waitFor(predicate) {
  for (let i = 0; i < 300; i++) {
    if (await predicate()) return;
    await sleep(75);
  }
  throw new Error("artifact smoke timed out");
}

try {
  let pgUrl = process.env.WEAVER_TEST_PG_URL;
  if (process.argv.includes("--docker")) {
    const password = randomUUID();
    container = docker("run", "--rm", "-d", "-e", "POSTGRES_PASSWORD=" + password,
      "-p", "127.0.0.1::5432", "postgres:16-alpine");
    const port = docker("port", container, "5432/tcp").split(":").at(-1);
    pgUrl = "postgresql://postgres:" + password + "@127.0.0.1:" + port + "/postgres";
    await waitFor(() => {
      try { return docker("exec", container, "pg_isready", "-h", "127.0.0.1", "-U", "postgres").includes("accepting connections"); }
      catch { return false; }
    });
  }
  assert.ok(pgUrl, "use --docker or set WEAVER_TEST_PG_URL for a local test database");
  const url = new URL(pgUrl);
  assert.ok(["localhost", "127.0.0.1", "[::1]"].includes(url.hostname) && !url.search);
  admin = new pg.Client({ connectionString: pgUrl });
  await admin.connect();
  await admin.query("CREATE DATABASE " + name);
  created = true;
  url.pathname = "/" + name;
  platform.listen(0, "127.0.0.1");
  await once(platform, "listening");
  const base = "http://127.0.0.1:" + platform.address().port;
  await writeFile(approvals, codeArtifact.digest);
  async function start(replica, options = {}) {
    const host = fileURLToPath(new URL("src/host.mjs", import.meta.url));
    const child = spawn(process.execPath, [...(options.nodeArgs ?? []), host], {
      env: {
        PORT: "0", RUNTIME_DRAIN_TOKEN: drainToken, WEAVER_DATA_DIR: join(root, replica), WEAVER_MODEL_MODE: "loopback",
        WEAVER_RUNTIME_ID: binding.runtimeId, WEAVER_PLATFORM_TOKEN: token,
        WEAVER_PLATFORM_URL: base, WEAVER_LOOPBACK_BASE_URL: base + "/v1",
        WEAVER_STORAGE_URL: url.href, WEAVER_RUNTIME_RELEASE_DIGEST: runtimeReleaseDigest,
        WEAVER_COMPOSITION_ID: compositionId, WEAVER_COMPOSITION_TOOLS: "color_count",
        WEAVER_ARTIFACT_BASE_URL: base + "/", WEAVER_ARTIFACT_APPROVALS: approvals,
        WEAVER_ARTIFACT_CACHE_DIR: join(root, replica, "cache"),
        ...options.env,
      }, stdio: ["ignore", "pipe", "pipe"],
    });
    children.add(child);
    const [chunk] = await Promise.race([once(child.stdout, "data"), once(child, "exit")]);
    const port = JSON.parse(String(chunk)).listening;
    assert.ok(port);
    return {
      lookup: () => globalThis.fetch("http://127.0.0.1:" + port + "/runtime/v1/admission/" + binding.deploymentRevisionId,
        { headers: { authorization: "Bearer " + token } }),
      post: (action, data, auth = token) => globalThis.fetch("http://127.0.0.1:" + port + "/runtime/v1/" + action, {
        method: "POST", headers: { authorization: "Bearer " + auth, "content-type": "application/json" },
        body: JSON.stringify(data),
      }),
      stop: async () => {
        child.kill("SIGTERM");
        const [status] = await once(child, "exit");
        assert.equal(status, 0);
        children.delete(child);
      },
    };
  }
  const submit = async (host, text) => {
    const runId = randomUUID();
    const response = await host.post("runs", { ...binding, runId, conversationId, input: { text },
      callbackBaseUrl: base, agent: { documentCanonical: canonicalJson(doc), codeArtifactDigest: codeArtifact.digest } });
    assert.equal(response.status, 202);
    return runId;
  };
  const result = async runId => {
    const find = () => records.callbacks.find(x => x.runId === runId && x.outcome);
    await waitFor(find);
    return find();
  };
  const a = await start("A");
  // Hold the initializer behind another transaction so concurrent first
  // requests cannot accidentally win a race against CREATE TABLE.
  const lock = new pg.Client({ connectionString: url.href });
  await lock.connect();
  try {
    await lock.query("SELECT pg_advisory_lock(hashtext('weaver_run_cancellations'))");
    const cancelPath = "runs/" + randomUUID() + "/cancel";
    const requests = Promise.all([a.post(cancelPath, {}), a.post(cancelPath, {})]);
    await waitFor(async () => (await lock.query(
      "SELECT 1 FROM pg_locks WHERE database=(SELECT oid FROM pg_database WHERE datname=current_database()) AND locktype='advisory' AND NOT granted"
    )).rowCount > 0);
    await lock.query("SELECT pg_advisory_unlock_all()");
    assert.deepEqual((await requests).map(response => response.status), [202, 202]);
    assert.equal((await lock.query("SELECT run_id FROM weaver_run_cancellations")).rowCount, 1);
  } finally {
    await lock.end();
  }
  const admit = () => a.post("admission", { ...binding, schemaVersion: 1, runtimeReleaseDigest, compositionId,
    artifactDocumentCanonical: canonicalJson(doc), policy: { policyId: "pi-durable-standard", policyVersion: 1, timeoutMs: 20000, maxOutputTokens: 1024 }, expectedHostStateLineageId: hostStateLineageId,
    requestDigest: "sha256:" + "e".repeat(64) });
  let resumeAdmission;
  blockedDownload = new Promise(resolve => { resumeAdmission = resolve; });
  const pendingAdmission = admit();
  await waitFor(() => records.downloads === 1);
  await rm(approvals);
  resumeAdmission();
  assert.equal((await pendingAdmission).status, 503);
  await writeFile(approvals, codeArtifact.digest);
  for (const fault of ["unavailable", "invalid"]) {
    receiptFailure = fault;
    assert.equal((await admit()).status, 503, fault);
    assert.equal((await a.lookup()).status, 404, "no false READY from a local-only receipt");
    assert.equal(receipt, undefined);
  }
  receiptFailure = null;
  const cachePath = join(root, "A", "confirmed-admissions");
  await writeFile(cachePath, "block cache directory");
  const admission = await admit();
  assert.equal((await a.lookup()).status, 200);
  await rm(cachePath);
  assert.equal(admission.status, 200);
  assert.equal((await admission.json()).codeArtifactDigest, codeArtifact.digest);
  for (const agent of [
    { documentCanonical: canonicalJson(doc) },
    { documentCanonical: canonicalJson(doc), codeArtifactDigest: runtimeReleaseDigest },
    { documentCanonical: canonicalJson({ ...doc, codeArtifact: null }), codeArtifactDigest: codeArtifact.digest },
    { documentCanonical: "{}", codeArtifactDigest: codeArtifact.digest },
  ]) {
    const rejected = await a.post("runs", { ...binding, runId: randomUUID(), conversationId, input: {},
      callbackBaseUrl: base, agent });
    assert.equal(rejected.status, 422);
  }
  const initialHydrations = records.hydrations;
  for (const status of [503, 422]) {
    if (status === 503) await rm(approvals);
    else await writeFile(approvals, "");
    assert.equal((await a.lookup()).status, status);
    const rejected = await a.post("runs", { ...binding, runId: randomUUID(), conversationId, input: {},
      callbackBaseUrl: base, agent: { documentCanonical: canonicalJson(doc), codeArtifactDigest: codeArtifact.digest } });
    assert.equal(rejected.status, status);
  }
  await writeFile(approvals, codeArtifact.digest);
  assert.equal(records.hydrations, initialHydrations + 2);
  const plain = { ...doc };
  delete plain.codeArtifact;
  const legacy = { ...binding, deploymentRevisionId: legacyRevision,
    artifact: { ...binding.artifact, digest: digestOf(plain), uri: "weaver-agent-data:" + digestOf(plain) } };
  const oldDir = join(root, "A", "admissions");
  await mkdir(oldDir, { recursive: true });
  await writeFile(join(oldDir, legacyRevision + ".json"), JSON.stringify({ ...legacy, runtimeReleaseDigest,
    hostStateLineageId, policy: { policyId: "pi-durable-standard", policyVersion: 1, timeoutMs: 20000, maxOutputTokens: 1024 } }));
  for (legacyStatus of [404, 503]) {
    const runId = randomUUID();
    const response = await a.post("runs", { ...legacy, runId, conversationId: randomUUID(), input: { text: "legacy" },
      callbackBaseUrl: base, agent: { documentCanonical: canonicalJson(plain) } });
    assert.equal(response.status, 202);
    assert.equal((await result(runId)).outcome, "failed");
    assert.equal(records.models.length, 0);
  }
  const owner = randomUUID();
  const drain = (host, action, id = owner) =>
    host.post("rollout-drain", { runtimeId: binding.runtimeId, owner: id, action }, drainToken);
  assert.equal((await a.post("rollout-drain", {})).status, 403);
  const status = await (await drain(a, "status")).json();
  assert.equal(status.accepting, true);
  assert.equal(status.hostStateLineageId, hostStateLineageId);
  assert.equal(status.runtimeReleaseDigest, runtimeReleaseDigest);
  assert.equal(status.compositionId, compositionId);
  assert.match(status.compositionDigest, /^sha256:[0-9a-f]{64}$/);
  assert.equal(status.approvalDigest, digestOf([codeArtifact.digest]));
  assert.equal(status.codeArtifactTarget.harnessVersion, codeArtifact.harnessVersion);
  assert.equal(status.codeArtifactTarget.platform, codeArtifact.platform);
  assert.equal((await (await drain(a, "hold")).json()).busy, false);
  assert.equal((await drain(a, "seal")).status, 200);
  assert.equal((await drain(a, "status")).status, 503);
  assert.equal((await drain(a, "release", randomUUID())).status, 409);
  const blocked = randomUUID();
  const refused = await a.post("runs", { ...binding, runId: blocked, input: {}, callbackBaseUrl: base });
  assert.equal(refused.status, 503);
  assert.equal(refused.headers.get("X-Weaver-Run-Not-Accepted"), blocked);
  assert.equal((await a.post("admission", {})).status, 503);
  assert.equal((await drain(a, "release")).status, 200);
  const first = await result(await submit(a, "ALPHA-314"));
  assert.equal(first.outcome, "succeeded", first.summary);
  await a.stop();
  const b = await start("B");
  const second = await result(await submit(b, "BRAVO-315"));
  assert.equal(second.outcome, "succeeded", second.summary);
  assert.equal(records.downloads, 2);
  assert.equal(records.hydrations, initialHydrations + 3);
  assert.equal(records.models.length, 4);
  assert.match(JSON.stringify(records.models[2]), /ALPHA-314/);
  assert.match(JSON.stringify(records.models[2]), /BRAVO-315/);
  for (const turn of [1, 3]) {
    const output = records.models[turn].at(-1);
    assert.equal(output.role, "tool");
    assert.match(JSON.stringify(output.content), /count.{1,5}2/);
    assert.match(JSON.stringify(output.content), /patternLength.{1,5}169/);
  }
  const evidence = records.callbacks.flatMap(x => x.events ?? []).filter(x => x.type === "agent.artifact.loaded");
  assert.deepEqual(evidence.map(x => x.payload.digest), [codeArtifact.digest, codeArtifact.digest]);
  await writeFile(approvals, [codeArtifact.digest, versionB.codeArtifact.digest].join("\n"));
  const admissionB = await b.post("admission", { ...bindingB, schemaVersion: 1, runtimeReleaseDigest, compositionId,
    artifactDocumentCanonical: canonicalJson(docB), policy: { policyId: "pi-durable-standard", policyVersion: 1,
      timeoutMs: 20000, maxOutputTokens: 1024 }, expectedHostStateLineageId: hostStateLineageId,
    requestDigest: "sha256:" + "c".repeat(64) });
  assert.equal(admissionB.status, 200);
  const standalone = async (host, runId, version, document, text) => {
    const accepted = await host.post("runs", { ...version, runId, input: { text, conversationId },
      callbackBaseUrl: base, agent: { documentCanonical: canonicalJson(document), codeArtifactDigest: document.codeArtifact.digest } });
    assert.equal(accepted.status, 202);
    const outcome = await result(runId);
    assert.equal(outcome.outcome, "succeeded", outcome.summary);
  };
  const independent = randomUUID();
  await Promise.all([standalone(b, independent, binding, doc, "ONLY-A"),
    standalone(b, randomUUID(), bindingB, docB, "ONLY-B")]);
  for (const [tag, other, length] of [["ONLY-A", "ONLY-B", 169], ["ONLY-B", "ONLY-A", 158]]) {
    const calls = records.models.slice(4).filter(messages => JSON.stringify(messages).includes(tag));
    assert.equal(calls.length, 2);
    assert.doesNotMatch(JSON.stringify(calls), new RegExp(other + "|ALPHA-314|BRAVO-315"));
    assert.match(JSON.stringify(calls[1].at(-1)), new RegExp("patternLength.{1,5}" + length));
  }
  await b.stop();
  const restarted = await start("restarted");
  const previous = records.callbacks.filter(x => x.runId === independent && x.outcome).length;
  await standalone(restarted, independent, binding, doc, "ONLY-A");
  await restarted.stop();
  assert.equal(records.callbacks.filter(x => x.runId === independent && x.outcome).length, previous);
  assert.equal(records.callbacks.flatMap(x => x.events ?? []).filter(x => x.runId === independent && x.type === "run.started").length, 1);
  assert.equal(records.models.length, 8, "reopened run must reuse the committed answer");
  const c = await start("C");
  const d = await start("D");
  for (const [holder, receiver] of [[c, d], [d, c]]) {
    let unblock;
    blockedDownload = new Promise(resolve => { unblock = resolve; });
    const before = records.downloads;
    const id = await submit(holder, "cancel during load");
    await waitFor(() => records.downloads > before);
    assert.equal((await (await drain(holder, "hold")).json()).busy, true);
    const cancelled = await receiver.post("runs/" + id + "/cancel", {});
    assert.equal(cancelled.status, 202);
    unblock();
    assert.equal((await result(id)).outcome, "cancelled");
    assert.equal((await drain(holder, "release")).status, 200);
  }
  assert.equal(records.models.length, 8);
  for (const [holder, receiver] of [[c, d], [d, c]]) {
    let resume;
    blockedModel = new Promise(resolve => { resume = resolve; });
    const before = records.models.length;
    const id = await submit(holder, "cancel during generation");
    await waitFor(() => records.models.length > before);
    assert.equal((await (await drain(holder, "hold")).json()).busy, true);
    assert.equal((await receiver.post("runs/" + id + "/cancel", {})).status, 202);
    try {
      assert.equal((await result(id)).outcome, "cancelled");
      assert.equal(records.models.length, before + 1);
    } finally {
      resume();
    }
    assert.equal((await drain(holder, "release")).status, 200);
  }
  let unblock;
  blockedModel = new Promise(resolve => { unblock = resolve; });
  const beforeCancel = records.models.length;
  const active = await submit(c, "cancel with failed persistence");
  await waitFor(() => records.models.length > beforeCancel);
  const dir = join(root, "C", "runs");
  await rename(dir, dir + ".offline");
  try {
    assert.equal((await c.post("runs/" + active + "/cancel", {})).status, 503);
  } finally {
    await rename(dir + ".offline", dir);
  }
  assert.equal((await c.post("runs/" + active + "/cancel", {})).status, 202);
  assert.equal((await result(active)).outcome, "cancelled");
  unblock();
  const postRun = (host, runId, text) => host.post("runs", { ...binding, runId, conversationId, input: { text },
    callbackBaseUrl: base, agent: { documentCanonical: canonicalJson(doc), codeArtifactDigest: codeArtifact.digest } });
  const storedOutcome = async (runId) => {
    const db = new pg.Client({ connectionString: url.href });
    await db.connect();
    try {
      const stored = await db.query("SELECT payload FROM weaver_run_callbacks WHERE run_id=$1", [runId]);
      return stored.rows[0] ? JSON.parse(stored.rows[0].payload).result?.outcome : null;
    } finally {
      await db.end();
    }
  };
  const idle = async host => {
    await waitFor(async () => !(await (await drain(host, "hold")).json()).busy);
    assert.equal((await drain(host, "release")).status, 200);
  };
  {
    let resume;
    blockedModel = new Promise(resolve => { resume = resolve; });
    const before = records.models.length;
    const runId = randomUUID();
    assert.equal((await postRun(c, runId, "hold-replay")).status, 202);
    await waitFor(() => records.models.length > before);
    assert.equal((await (await drain(c, "hold")).json()).busy, true);
    const replay = await postRun(c, runId, "hold-replay");
    assert.equal(replay.status, 202);
    assert.equal((await replay.json()).executionId, "pi-durable-" + runId);
    assert.equal((await postRun(d, runId, "hold-replay")).status, 202);
    resume();
    assert.equal((await result(runId)).outcome, "succeeded");
    assert.equal(records.models.filter(messages => JSON.stringify(messages).includes("hold-replay")).length, 2);
    assert.equal(await storedOutcome(runId), "succeeded");
    await idle(c);
    await idle(d);
  }
  {
    let resume;
    blockedModel = new Promise(resolve => { resume = resolve; });
    const before = records.models.length;
    const runId = randomUUID();
    const submitted = await Promise.all([postRun(c, runId, "dual-submit"), postRun(d, runId, "dual-submit")]);
    assert.deepEqual(submitted.map(response => response.status), [202, 202]);
    await waitFor(() => records.models.length > before);
    resume();
    assert.equal((await result(runId)).outcome, "succeeded");
    assert.equal(records.models.filter(messages => JSON.stringify(messages).includes("dual-submit")).length, 2);
    assert.equal(await storedOutcome(runId), "succeeded");
    await idle(c);
    await idle(d);
  }
  const e = await start("E");
  {
    let resume;
    blockedModel = new Promise(resolve => { resume = resolve; });
    const before = records.models.length;
    const runId = randomUUID();
    assert.equal((await postRun(c, runId, "prep-fail")).status, 202);
    await waitFor(() => records.models.length > before);
    assert.equal((await (await drain(c, "hold")).json()).busy, true);
    getReceiptStatus = 503;
    artifactStatus = 503;
    assert.equal((await postRun(e, runId, "prep-fail")).status, 202);
    resume();
    assert.equal((await result(runId)).outcome, "succeeded");
    assert.equal(records.models.filter(messages => JSON.stringify(messages).includes("prep-fail")).length, 2);
    assert.equal(await storedOutcome(runId), "succeeded");
    await idle(c);
    await idle(e);
    getReceiptStatus = 200;
    artifactStatus = 200;
  }
  const holder = await start("F", {
    nodeArgs: ["--import", fileURLToPath(new URL("test-support/checkpoint-fault.mjs", import.meta.url))],
    env: { WEAVER_CHECKPOINT_FAULTS: "1" },
  });
  {
    let resume;
    blockedModel = new Promise(resolve => { resume = resolve; });
    const before = records.models.length;
    const runId = randomUUID();
    assert.equal((await postRun(holder, runId, "checkpoint-fault")).status, 202);
    await waitFor(() => records.models.length > before);
    assert.equal((await (await drain(holder, "hold")).json()).busy, true);
    getReceiptStatus = 503;
    artifactStatus = 503;
    assert.equal((await postRun(e, runId, "checkpoint-fault")).status, 202);
    resume();
    assert.equal((await result(runId)).outcome, "succeeded");
    assert.equal(records.models.filter(messages => JSON.stringify(messages).includes("checkpoint-fault")).length, 2);
    assert.equal(await storedOutcome(runId), "succeeded");
    await idle(holder);
    await idle(e);
    getReceiptStatus = 200;
    artifactStatus = 200;
  }
  console.log(JSON.stringify({ ok: true, crossReplica: true, cancelDuringGeneration: true, originalDigest: codeArtifact.digest,
    loadMs: evidence.map(x => x.payload.loadMs), cancelWhileLoading: true, holdReplay: true, dualSubmit: true, prepFail: true,
    checkpointFault: true }));
} finally {
  for (const child of children) child.kill("SIGKILL");
  platform.closeAllConnections();
  platform.close();
  if (created) await admin.query("DROP DATABASE " + name + " WITH (FORCE)").catch(() => {});
  if (admin) await admin.end().catch(() => {});
  if (container) docker("stop", "-t", "1", container);
  await clean(root);
  await rm(root, { recursive: true });
}
