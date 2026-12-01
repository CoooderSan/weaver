/**
 * Several Runs in flight at once must not cross their results.
 *
 * The host keeps live runs in memory and flushes callbacks per run, so a shared cursor or a
 * shared result buffer would deliver one run's outcome under another's identity. Each submit
 * here carries its own marker and each callback is checked against the Run that owns it.
 */
import { spawn } from "node:child_process";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { randomUUID } from "node:crypto";
import http from "node:http";

const TOKEN = "concurrency-token";
const RUNS = 8;
const port = 29000 + Math.floor(Math.random() * 400);
const base = `http://127.0.0.1:${port}`;
const dataDir = mkdtempSync(join(tmpdir(), "pi-durable-concurrency-"));

const callbacks = [];
const platform = http.createServer(async (req, res) => {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  callbacks.push({ url: req.url, body: JSON.parse(Buffer.concat(chunks).toString("utf8")) });
  res.writeHead(204).end();
});
await new Promise((resolve) => platform.listen(0, "127.0.0.1", resolve));
const callbackBase = `http://127.0.0.1:${platform.address().port}`;

const host = spawn(process.execPath, ["src/host.mjs"], {
  env: {
    ...process.env, PORT: String(port), WEAVER_PLATFORM_TOKEN: TOKEN, WEAVER_RUNTIME_ID: randomUUID(),
    WEAVER_DATA_DIR: dataDir, WEAVER_MODEL_MODE: "faux",
  },
  stdio: ["ignore", "pipe", "pipe"],
});
let log = "";
host.stdout.on("data", (chunk) => (log += chunk));
host.stderr.on("data", (chunk) => (log += chunk));

const body = (marker) => ({
  runId: randomUUID(), deploymentRevisionId: randomUUID(), agentVersionId: randomUUID(), runtimeId: randomUUID(),
  artifact: { uri: "weaver-agent-data:sha256:" + "a".repeat(64), digest: "sha256:" + "a".repeat(64), manifest: {} },
  input: { message: marker },
  callbackBaseUrl: callbackBase,
});

async function waitFor(predicate, label, timeoutMs = 30000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (await predicate()) return;
    await new Promise((resolve) => setTimeout(resolve, 50));
  }
  throw new Error(`timeout waiting for ${label}\n${log}`);
}

let exitCode = 0;
try {
  await waitFor(async () => { try { return (await fetch(`${base}/health`)).ok; } catch { return false; } }, "ready");
  await waitFor(async () => (await fetch(`${base}/runtime/v1/runs`, { headers: { authorization: `Bearer ${TOKEN}` } })).ok,
    "authorized reads");

  const submitted = Array.from({ length: RUNS }, (_, index) => body(`concurrent-${index}`));
  const accepted = await Promise.all(submitted.map((payload) => fetch(`${base}/runtime/v1/runs`, {
    method: "POST",
    headers: { "content-type": "application/json", authorization: `Bearer ${TOKEN}` },
    body: JSON.stringify(payload),
  })));
  const codes = accepted.map((response) => response.status);
  if (codes.some((code) => code !== 202)) throw new Error(`not every run was accepted: ${codes}`);

  await waitFor(() => callbacks.filter((entry) => entry.url.endsWith("/result")).length >= RUNS, "all results");

  const results = callbacks.filter((entry) => entry.url.endsWith("/result"));
  const byRun = new Map();
  for (const entry of results) {
    const runId = entry.url.split("/runs/")[1].split("/")[0];
    if (entry.body.runId !== runId) throw new Error(`result delivered under the wrong identity: ${runId}`);
    if (byRun.has(runId)) throw new Error(`run ${runId} reported twice`);
    byRun.set(runId, entry.body);
  }
  if (byRun.size !== RUNS) throw new Error(`expected ${RUNS} distinct results, saw ${byRun.size}`);
  for (const payload of submitted) {
    const result = byRun.get(payload.runId);
    if (!result || result.outcome !== "succeeded") throw new Error(`run ${payload.runId} did not succeed`);
  }

  console.log(JSON.stringify({
    ok: true,
    concurrentRuns: RUNS,
    distinctResults: byRun.size,
    noCrossTalk: true,
  }, null, 2));
} catch (failure) {
  exitCode = 1;
  console.error(JSON.stringify({ ok: false, error: String(failure?.message ?? failure).slice(0, 600) }, null, 2));
} finally {
  host.kill("SIGKILL");
  platform.close();
  setTimeout(() => process.exit(exitCode), 100);
}
