/**
 * Callback retry smoke: the platform endpoint fails the first two event posts
 * with 503. The host must retry with backoff and still deliver the terminal
 * result. Weaver event ingestion is idempotent by cursor, so at-least-once
 * delivery is safe.
 */
import http from "node:http";
import { spawn } from "node:child_process";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { randomUUID } from "node:crypto";

const TOKEN = "smoke-platform-token";
const RUNTIME_ID = randomUUID();
const RUN_ID = randomUUID();
const dataDir = mkdtempSync(join(tmpdir(), "pi-durable-retry-"));
const received = { events: [], result: null, eventAttempts: 0, resultAttempts: 0 };

const callback = http.createServer(async (req, res) => {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const body = JSON.parse(Buffer.concat(chunks).toString("utf8"));
  if (req.url.endsWith("/events")) {
    received.eventAttempts += 1;
    if (received.eventAttempts <= 2) {
      res.writeHead(503).end("{}");
      return;
    }
    received.events.push(...(body.events ?? []));
  }
  if (req.url.endsWith("/result")) {
    received.resultAttempts += 1;
    if (received.resultAttempts <= 1) {
      res.writeHead(503).end("{}");
      return;
    }
    received.result = body;
  }
  res.writeHead(200).end("{}");
});
await new Promise((resolve) => callback.listen(0, "127.0.0.1", resolve));
const callbackBaseUrl = `http://127.0.0.1:${callback.address().port}`;

const port = 19500 + Math.floor(Math.random() * 400);
const base = `http://127.0.0.1:${port}`;
let log = "";
const host = spawn(process.execPath, ["src/host.mjs"], {
  env: { ...process.env, PORT: String(port), WEAVER_PLATFORM_TOKEN: TOKEN, WEAVER_RUNTIME_ID: RUNTIME_ID, WEAVER_DATA_DIR: dataDir },
  stdio: ["ignore", "pipe", "pipe"],
});
host.stdout.on("data", (chunk) => (log += chunk));
host.stderr.on("data", (chunk) => (log += chunk));

async function waitFor(predicate, label, timeoutMs = 30000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (await predicate()) return;
    await new Promise((resolve) => setTimeout(resolve, 100));
  }
  throw new Error(`timeout waiting for ${label}\nlog:\n${log}`.slice(0, 1500));
}

let exitCode = 0;
try {
  await waitFor(async () => { try { return (await fetch(`${base}/health`)).ok; } catch { return false; } }, "health");
  const accepted = await fetch(`${base}/runtime/v1/runs`, {
    method: "POST",
    headers: { "content-type": "application/json", authorization: `Bearer ${TOKEN}` },
    body: JSON.stringify({
      runId: RUN_ID,
      deploymentRevisionId: randomUUID(),
      agentVersionId: randomUUID(),
      runtimeId: RUNTIME_ID,
      artifact: { uri: "weaver-agent-data:sha256:" + "a".repeat(64), digest: "sha256:" + "a".repeat(64), manifest: {} },
      input: { message: "retry delivery" },
      callbackBaseUrl,
    }),
  });
  if (accepted.status !== 202) throw new Error(`expected 202, got ${accepted.status}`);

  await waitFor(() => received.result !== null, "terminal result after retries");
  if (received.result.outcome !== "succeeded") throw new Error(`unexpected outcome ${received.result.outcome}`);
  if (received.eventAttempts < 3) throw new Error(`expected event retries, saw ${received.eventAttempts}`);
  if (received.resultAttempts < 2) throw new Error(`expected result retries, saw ${received.resultAttempts}`);
  console.log(JSON.stringify({
    ok: true,
    eventAttempts: received.eventAttempts,
    resultAttempts: received.resultAttempts,
    events: received.events.map((event) => event.type),
    outcome: received.result.outcome,
  }, null, 2));
} catch (failure) {
  exitCode = 1;
  console.error(JSON.stringify({ ok: false, error: String(failure?.message ?? failure) }, null, 2));
} finally {
  host.kill("SIGKILL");
  callback.close();
  setTimeout(() => process.exit(exitCode), 100);
}
