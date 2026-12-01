/**
 * One conversation runs one turn at a time, and only that.
 *
 * The lease has to be shared, so this drives two replicas against one database. The provider
 * records when each model call started and ended: two turns of one conversation may not overlap,
 * while two turns of different conversations must. Asserting on the intervals is what separates a
 * real lease from a lock that happens to serialize everything.
 */
import { spawn } from "node:child_process";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { randomUUID } from "node:crypto";
import http from "node:http";
import pg from "pg";

const PG = process.env.WEAVER_TEST_PG_URL ?? "postgresql://weaver@127.0.0.1:25434/postgres";
const base = PG.replace(/\/[^/]+$/u, "");
const database = `smoke_lease_${randomUUID().replaceAll("-", "")}`;
const connection = `${base}/${database}`;
const TOKEN = "lease-token";
const runtimeId = randomUUID();
const CALL_MS = 600;
const intervals = [];

const provider = http.createServer(async (req, res) => {
  for await (const _ of req) { /* drain */ }
  const started = Date.now();
  await new Promise((resolve) => setTimeout(resolve, CALL_MS));
  const finished = Date.now();
  intervals.push({ started, finished });
  res.writeHead(200, { "content-type": "text/event-stream" });
  res.write(`data: ${JSON.stringify({ id: "1", object: "chat.completion.chunk", created: 1, model: "loopback-1",
    choices: [{ index: 0, delta: { role: "assistant", content: "noted" }, finish_reason: null }] })}\n\n`);
  res.write(`data: ${JSON.stringify({ id: "1", object: "chat.completion.chunk", created: 1, model: "loopback-1",
    choices: [{ index: 0, delta: {}, finish_reason: "stop" }] })}\n\n`);
  res.end("data: [DONE]\n\n");
});
await new Promise((resolve) => provider.listen(0, "127.0.0.1", resolve));

const callbacks = [];
const platform = http.createServer(async (req, res) => {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  callbacks.push({ url: req.url, body: Buffer.concat(chunks).toString("utf8") });
  res.writeHead(204).end();
});
await new Promise((resolve) => platform.listen(0, "127.0.0.1", resolve));

const children = [];
function startHost(port) {
  const child = spawn(process.execPath, ["src/host.mjs"], {
    env: { ...process.env, PORT: String(port), WEAVER_PLATFORM_TOKEN: TOKEN, WEAVER_RUNTIME_ID: runtimeId,
      WEAVER_DATA_DIR: mkdtempSync(join(tmpdir(), `pi-lease-${port}-`)), WEAVER_MODEL_MODE: "loopback",
      WEAVER_LOOPBACK_BASE_URL: `http://127.0.0.1:${provider.address().port}/v1`, WEAVER_STORAGE_URL: connection },
    stdio: ["ignore", "pipe", "pipe"],
  });
  child.stderr.on("data", (chunk) => process.stderr.write(`[host ${port}] ${chunk}`));
  children.push(child);
  return `http://127.0.0.1:${port}`;
}

async function waitFor(predicate, label, timeoutMs = 30000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (await predicate()) return;
    await new Promise((resolve) => setTimeout(resolve, 100));
  }
  throw new Error(`timeout waiting for ${label}`);
}

const admin = new pg.Client({ connectionString: `${base}/postgres` });
let exitCode = 0;
try {
  await admin.connect();
  await admin.query(`CREATE DATABASE ${database}`);
  const a = startHost(29311);
  const b = startHost(29312);
  for (const origin of [a, b]) await waitFor(async () => {
    try { return (await fetch(`${origin}/health`)).ok; } catch { return false; }
  }, `ready ${origin}`);

  const headers = { "content-type": "application/json", authorization: `Bearer ${TOKEN}` };
  const submit = async (origin, conversationId) => {
    const runId = randomUUID();
    const response = await fetch(`${origin}/runtime/v1/runs`, { method: "POST", headers,
      body: JSON.stringify({ runId, deploymentRevisionId: randomUUID(), agentVersionId: randomUUID(), runtimeId,
        artifact: { uri: "weaver-agent-data:" + "a".repeat(64), digest: "sha256:" + "a".repeat(64), manifest: {} },
        input: { text: "turn" }, conversationId, callbackBaseUrl: `http://127.0.0.1:${platform.address().port}` }) });
    if (response.status !== 202) throw new Error(`submit rejected: ${response.status}`);
    await waitFor(() => callbacks.some((entry) => entry.url.includes(runId) && entry.url.endsWith("/result")),
      `result for ${runId}`, 60000);
    const body = callbacks.find((entry) => entry.url.includes(runId) && entry.url.endsWith("/result")).body;
    return JSON.parse(body);
  };

  const overlaps = (left, right) => left.started < right.finished && right.started < left.finished;

  // Same conversation, two replicas, at once: the two model calls must not overlap.
  const shared = randomUUID();
  const before = intervals.length;
  const [first, second] = await Promise.all([submit(a, shared), submit(b, shared)]);
  if (first.outcome !== "succeeded" || second.outcome !== "succeeded") {
    throw new Error(`same-conversation turns failed: ${first.outcome}/${second.outcome}`);
  }
  const sameConversationCalls = intervals.slice(before);
  if (sameConversationCalls.length !== 2) throw new Error(`expected 2 model calls, saw ${sameConversationCalls.length}`);
  if (overlaps(sameConversationCalls[0], sameConversationCalls[1])) {
    throw new Error("same conversation ran two turns at once");
  }

  // Different conversations: parallelism must still be allowed.
  const differentBefore = intervals.length;
  const [third, fourth] = await Promise.all([submit(a, randomUUID()), submit(b, randomUUID())]);
  if (third.outcome !== "succeeded" || fourth.outcome !== "succeeded") {
    throw new Error(`parallel turns failed: ${third.outcome}/${fourth.outcome}`);
  }
  const differentCalls = intervals.slice(differentBefore);
  if (!overlaps(differentCalls[0], differentCalls[1])) {
    throw new Error("different conversations were serialised");
  }

  const health = await (await fetch(`${a}/health`)).json();
  if (health.storage !== "shared") throw new Error(`readiness does not report the shared journal: ${JSON.stringify(health)}`);

  console.log(JSON.stringify({ ok: true, sameConversationSerialised: true, differentConversationsParallel: true,
    readinessReportsStorage: health.storage, calls: intervals.length }, null, 2));
} catch (failure) {
  exitCode = 1;
  console.error(JSON.stringify({ ok: false, error: String(failure?.message ?? failure).slice(0, 400) }, null, 2));
} finally {
  for (const child of children) child.kill("SIGKILL");
  provider.close();
  platform.close();
  await admin.query(`DROP DATABASE IF EXISTS ${database} WITH (FORCE)`).catch(() => undefined);
  await admin.end().catch(() => undefined);
  setTimeout(() => process.exit(exitCode), 100);
}
