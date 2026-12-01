/**
 * A conversation started on one replica must continue on another.
 *
 * That is the whole point of moving the journal into shared storage: the turn is a unit of work,
 * the conversation is the durable thing, and any replica may serve the next turn. The loopback
 * provider records what it was asked, so continuity is proven by the second request carrying the
 * first turn rather than by trusting a status field.
 */
import { spawn } from "node:child_process";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { randomUUID } from "node:crypto";
import http from "node:http";

const PG = process.env.WEAVER_TEST_PG_URL ?? "postgresql://weaver@127.0.0.1:25434/postgres";
const base = PG.replace(/\/[^/]+$/u, "");
const database = `smoke_conv_${randomUUID().replaceAll("-", "")}`;
const connection = `${base}/${database}`;
const TOKEN = "shared-token";
const runtimeId = randomUUID();
const conversationId = randomUUID();
const requests = [];

const provider = http.createServer(async (req, res) => {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  try { requests.push(JSON.parse(Buffer.concat(chunks).toString("utf8"))); } catch { /* ignore */ }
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

const children = [];
function startHost(port) {
  const child = spawn(process.execPath, ["src/host.mjs"], {
    env: { ...process.env, PORT: String(port), WEAVER_PLATFORM_TOKEN: TOKEN, WEAVER_RUNTIME_ID: runtimeId,
      WEAVER_DATA_DIR: mkdtempSync(join(tmpdir(), `pi-shared-${port}-`)), WEAVER_MODEL_MODE: "loopback",
      WEAVER_LOOPBACK_BASE_URL: `http://127.0.0.1:${provider.address().port}/v1`,
      WEAVER_STORAGE_URL: connection },
    stdio: ["ignore", "pipe", "pipe"],
  });
  child.stdout.on("data", () => {});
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

let exitCode = 0;
const pg = (await import("pg")).default;
const admin = new pg.Client({ connectionString: `${base}/postgres` });
try {
  // The shared journal must exist before a replica opens it.
  await admin.connect();
  await admin.query(`CREATE DATABASE ${database}`);
  const a = startHost(29011);
  const b = startHost(29012);
  for (const origin of [a, b]) await waitFor(async () => {
    try { return (await fetch(`${origin}/health`)).ok; } catch { return false; }
  }, `ready ${origin}`);

  const headers = { "content-type": "application/json", authorization: `Bearer ${TOKEN}` };
  const submit = async (origin, runId, text) => {
    const response = await fetch(`${origin}/runtime/v1/runs`, {
      method: "POST", headers,
      body: JSON.stringify({ runId, deploymentRevisionId: randomUUID(), agentVersionId: randomUUID(),
        runtimeId, artifact: { uri: "weaver-agent-data:" + "a".repeat(64), digest: "sha256:" + "a".repeat(64), manifest: {} },
        input: { text }, conversationId, callbackBaseUrl: `http://127.0.0.1:${platform.address().port}` }),
    });
    if (response.status !== 202) throw new Error(`submit rejected: ${response.status}`);
    await waitFor(() => callbacks.some((entry) => entry.url.includes(runId) && entry.url.endsWith("/result")),
      `result for ${runId}`);
    return callbacks.find((entry) => entry.url.includes(runId) && entry.url.endsWith("/result")).body;
  };

  const first = await submit(a, randomUUID(), "ALPHA-2763");
  if (first.outcome !== "succeeded") throw new Error(`first turn produced ${first.outcome}: ${String(first.summary).slice(0, 200)}`);
  const second = await submit(b, randomUUID(), "BRAVO-9812");
  if (second.outcome !== "succeeded") throw new Error(`second turn produced ${second.outcome}`);

  // Continuity is only real if the second replica's request carried the first turn.
  const last = JSON.stringify(requests.at(-1));
  if (!last.includes("ALPHA-2763")) throw new Error("second replica did not see the first turn");

  console.log(JSON.stringify({ ok: true, sharedConversation: true, copiedFirstTurn: true,
    modelCalls: requests.length }, null, 2));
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
