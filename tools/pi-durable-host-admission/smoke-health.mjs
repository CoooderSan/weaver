/**
 * Readiness smoke: /health reports starting -> ready with a release digest,
 * admits work only while ready, and turns 503 while draining (SIGTERM).
 */
import { spawn } from "node:child_process";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { randomUUID } from "node:crypto";

const RELEASE = "sha256:" + "c".repeat(64);
const port = 21000 + Math.floor(Math.random() * 400);
const base = `http://127.0.0.1:${port}`;
const dataDir = mkdtempSync(join(tmpdir(), "pi-durable-health-"));
let log = "";
const host = spawn(process.execPath, ["src/host.mjs"], {
  env: {
    ...process.env, PORT: String(port), WEAVER_PLATFORM_TOKEN: "t",
    WEAVER_RUNTIME_ID: randomUUID(), WEAVER_DATA_DIR: dataDir,
    WEAVER_RUNTIME_RELEASE_DIGEST: RELEASE,
  },
  stdio: ["ignore", "pipe", "pipe"],
});
host.stdout.on("data", (chunk) => (log += chunk));
host.stderr.on("data", (chunk) => (log += chunk));

async function waitFor(predicate, label, timeoutMs = 20000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (await predicate()) return;
    await new Promise((resolve) => setTimeout(resolve, 50));
  }
  throw new Error(`timeout waiting for ${label}\n${log}`.slice(0, 1000));
}

let exitCode = 0;
try {
  await waitFor(async () => { try { return (await fetch(`${base}/health`)).ok; } catch { return false; } }, "ready");
  const ready = await (await fetch(`${base}/health`)).json();
  if (ready.status !== "ready") throw new Error(`expected ready, got ${ready.status}`);
  if (ready.releaseDigest !== RELEASE) throw new Error(`release digest not reported: ${ready.releaseDigest}`);

  process.kill(host.pid, "SIGTERM");
  await waitFor(async () => {
    try { return (await fetch(`${base}/health`)).status === 503; } catch { return false; }
  }, "draining 503");

  const health = await fetch(`${base}/health`);
  const body = await health.json();
  if (body.status !== "draining") throw new Error(`expected draining, got ${body.status}`);

  const rejected = await fetch(`${base}/runtime/v1/runs`, {
    method: "POST",
    headers: { "content-type": "application/json", authorization: "Bearer t" },
    body: JSON.stringify({ runId: randomUUID(), callbackBaseUrl: base, input: {} }),
  });
  if (rejected.status !== 503) throw new Error(`expected 503 while draining, got ${rejected.status}`);

  console.log(JSON.stringify({ ok: true, ready: "ready", draining: body.status, rejectedNewWork: rejected.status }, null, 2));
} catch (failure) {
  exitCode = 1;
  console.error(JSON.stringify({ ok: false, error: String(failure?.message ?? failure) }, null, 2));
} finally {
  host.kill("SIGKILL");
  setTimeout(() => process.exit(exitCode), 100);
}
