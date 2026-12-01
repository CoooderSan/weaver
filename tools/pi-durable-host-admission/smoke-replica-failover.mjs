/**
 * A replica that dies mid-turn must not take the conversation with it.
 *
 * This is the property a rolling update depends on: the pod goes away, another replica finishes.
 * The turn itself is lost (the model call was in flight), but the conversation is not — the input
 * was committed to the journal before generation, so the next replica sees it. The lease is what
 * has to recover: without an expiry the dead replica would hold the conversation forever.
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
const database = `smoke_failover_${randomUUID().replaceAll("-", "")}`;
const connection = `${base}/${database}`;
const TOKEN = "failover-token";
const runtimeId = randomUUID();
const conversationId = randomUUID();
const requests = [];

const provider = http.createServer(async (req, res) => {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  try { requests.push(JSON.parse(Buffer.concat(chunks).toString("utf8"))); } catch { /* ignore */ }
  // The first call is killed mid-flight with its replica; later calls answer normally.
  await new Promise((resolve) => setTimeout(resolve, requests.length === 1 ? 30_000 : 100));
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
  callbacks.push({ url: req.url, body: JSON.parse(Buffer.concat(chunks).toString("utf8")) });
  res.writeHead(204).end();
});
await new Promise((resolve) => platform.listen(0, "127.0.0.1", resolve));

const children = new Map();
function startHost(port) {
  const child = spawn(process.execPath, ["src/host.mjs"], {
    env: { ...process.env, PORT: String(port), WEAVER_PLATFORM_TOKEN: TOKEN, WEAVER_RUNTIME_ID: runtimeId,
      WEAVER_DATA_DIR: mkdtempSync(join(tmpdir(), `pi-failover-${port}-`)), WEAVER_MODEL_MODE: "loopback",
      WEAVER_LOOPBACK_BASE_URL: `http://127.0.0.1:${provider.address().port}/v1`, WEAVER_STORAGE_URL: connection },
    stdio: ["ignore", "pipe", "pipe"],
  });
  child.stderr.on("data", () => {});
  children.set(port, child);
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
  const a = startHost(29411);
  const b = startHost(29412);
  for (const origin of [a, b]) await waitFor(async () => {
    try { return (await fetch(`${origin}/health`)).ok; } catch { return false; }
  }, `ready ${origin}`);

  const headers = { "content-type": "application/json", authorization: `Bearer ${TOKEN}` };
  const submit = async (origin, text) => {
    const runId = randomUUID();
    const response = await fetch(`${origin}/runtime/v1/runs`, { method: "POST", headers,
      body: JSON.stringify({ runId, deploymentRevisionId: randomUUID(), agentVersionId: randomUUID(), runtimeId,
        artifact: { uri: "weaver-agent-data:" + "a".repeat(64), digest: "sha256:" + "a".repeat(64), manifest: {} },
        input: { text }, conversationId, callbackBaseUrl: `http://127.0.0.1:${platform.address().port}` }) });
    if (response.status !== 202) throw new Error(`submit rejected: ${response.status}`);
    return runId;
  };

  // Turn one starts on replica A and is killed while the model is still answering.
  const killedRun = await submit(a, "ALPHA-FAILOVER");
  await waitFor(() => requests.length === 1, "first model call");
  children.get(29411).kill("SIGKILL");
  children.delete(29411);

  // Turn two, same conversation, must be served by the surviving replica without waiting for a
  // full turn budget: the lease expiry, not the turn length, bounds the takeover.
  const startedAt = Date.now();
  const secondRun = await submit(b, "BRAVO-FAILOVER");
  await waitFor(() => callbacks.some((entry) => entry.url.includes(secondRun) && entry.url.endsWith("/result")),
    "second result", 120_000);
  const takeoverMs = Date.now() - startedAt;
  const result = callbacks.find((entry) => entry.url.includes(secondRun) && entry.url.endsWith("/result")).body;
  if (result.outcome !== "succeeded") throw new Error(`surviving turn failed: ${String(result.summary).slice(0, 200)}`);
  if (takeoverMs > 60_000) throw new Error(`takeover took ${takeoverMs}ms`);

  // The conversation must carry the killed turn's input: durability is the journal, not the process.
  const last = JSON.stringify(requests.at(-1));
  if (!last.includes("ALPHA-FAILOVER")) throw new Error("the surviving replica lost the killed turn's input");

  console.log(JSON.stringify({ ok: true, replicaKilled: true, takeoverMs, recoveredConversation: true,
    killedRun, modelCalls: requests.length }, null, 2));
} catch (failure) {
  exitCode = 1;
  console.error(JSON.stringify({ ok: false, error: String(failure?.message ?? failure).slice(0, 400) }, null, 2));
} finally {
  for (const child of children.values()) child.kill("SIGKILL");
  provider.close();
  platform.close();
  await admin.query(`DROP DATABASE IF EXISTS ${database} WITH (FORCE)`).catch(() => undefined);
  await admin.end().catch(() => undefined);
  setTimeout(() => process.exit(exitCode), 100);
}
