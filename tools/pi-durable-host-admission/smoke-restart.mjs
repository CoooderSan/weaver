/**
 * Restart recovery smoke: accept a Run, hard-kill the host while its generation
 * is still live, restart on the same data directory, and assert the adapter
 * still delivers events and a terminal result. This exercises pi-durable task
 * checkpointing through the Weaver adapter surface.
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
const received = { events: [], result: null };
const dataDir = mkdtempSync(join(tmpdir(), "pi-durable-restart-"));

const callback = http.createServer(async (req, res) => {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const body = JSON.parse(Buffer.concat(chunks).toString("utf8"));
  if (req.url.endsWith("/events")) received.events.push(...(body.events ?? []));
  if (req.url.endsWith("/result")) received.result = body;
  res.writeHead(200).end("{}");
});
await new Promise((resolve) => callback.listen(0, "127.0.0.1", resolve));
const callbackBaseUrl = `http://127.0.0.1:${callback.address().port}`;

const port = 19000 + Math.floor(Math.random() * 500);
const base = `http://127.0.0.1:${port}`;
const env = {
  ...process.env,
  PORT: String(port),
  WEAVER_PLATFORM_TOKEN: TOKEN,
  WEAVER_RUNTIME_ID: RUNTIME_ID,
  WEAVER_DATA_DIR: dataDir,
  WEAVER_FAUX_DELAY_MS: "4000",
};
let log = "";
function startHost() {
  const child = spawn(process.execPath, ["src/host.mjs"], { env, stdio: ["ignore", "pipe", "pipe"] });
  child.stdout.on("data", (chunk) => (log += chunk));
  child.stderr.on("data", (chunk) => (log += chunk));
  return child;
}
async function waitFor(predicate, label, timeoutMs = 30000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (await predicate()) return;
    await new Promise((resolve) => setTimeout(resolve, 100));
  }
  throw new Error(`timeout waiting for ${label}\nlog:\n${log}`.slice(0, 2000));
}
async function healthy() {
  try { return (await fetch(`${base}/health`)).ok; } catch { return false; }
}

let exitCode = 0;
let host = startHost();
try {
  await waitFor(healthy, "first host health");
  const accepted = await fetch(`${base}/runtime/v1/runs`, {
    method: "POST",
    headers: { "content-type": "application/json", authorization: `Bearer ${TOKEN}` },
    body: JSON.stringify({
      runId: RUN_ID,
      deploymentRevisionId: randomUUID(),
      agentVersionId: randomUUID(),
      runtimeId: RUNTIME_ID,
      artifact: { uri: "weaver-agent-data:sha256:" + "a".repeat(64), digest: "sha256:" + "a".repeat(64), manifest: {} },
      input: { message: "restart recovery" },
      callbackBaseUrl,
    }),
  });
  if (accepted.status !== 202) throw new Error(`expected 202, got ${accepted.status}`);
  await waitFor(() => received.events.some((event) => event.type === "run.started"), "run.started");

  // Hard kill while the 4s generation is still in flight.
  host.kill("SIGKILL");
  await new Promise((resolve) => setTimeout(resolve, 300));

  host = startHost();
  await waitFor(healthy, "restarted host health");
  await waitFor(() => received.result !== null, "terminal result after restart");

  if (received.result.outcome !== "succeeded") {
    throw new Error(`expected succeeded after restart, got ${JSON.stringify(received.result)}`);
  }
  if (!received.events.some((event) => event.type === "run.resumed")) {
    throw new Error("expected a run.resumed event from the restarted host");
  }
  console.log(JSON.stringify({
    ok: true,
    events: received.events.map((event) => event.type),
    outcome: received.result.outcome,
    output: received.result.output,
  }, null, 2));
} catch (failure) {
  exitCode = 1;
  console.error(JSON.stringify({ ok: false, error: String(failure?.message ?? failure) }, null, 2));
} finally {
  host.kill("SIGKILL");
  callback.close();
  setTimeout(() => process.exit(exitCode), 100);
}
