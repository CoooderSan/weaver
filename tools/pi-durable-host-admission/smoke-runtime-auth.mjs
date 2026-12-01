/**
 * The runtime surface is not a public API.
 *
 * Reads expose run input and results, and cancel can stop work another client owns, so
 * every /runtime/v1 route requires the platform bearer. /health stays open because
 * probes cannot carry a secret.
 */
import { spawn } from "node:child_process";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { randomUUID } from "node:crypto";

const TOKEN = "runtime-auth-token";
const port = 27500 + Math.floor(Math.random() * 400);
const base = `http://127.0.0.1:${port}`;
const RUN_ID = randomUUID();
const dataDir = mkdtempSync(join(tmpdir(), "pi-durable-runtime-auth-"));
let log = "";

const host = spawn(process.execPath, ["src/host.mjs"], {
  env: { ...process.env, PORT: String(port), WEAVER_PLATFORM_TOKEN: TOKEN, WEAVER_RUNTIME_ID: randomUUID(), WEAVER_DATA_DIR: dataDir },
  stdio: ["ignore", "pipe", "pipe"],
});
host.stdout.on("data", (chunk) => (log += chunk));
host.stderr.on("data", (chunk) => (log += chunk));

const auth = { authorization: `Bearer ${TOKEN}` };
async function waitFor(predicate, label, timeoutMs = 20000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (await predicate()) return;
    await new Promise((resolve) => setTimeout(resolve, 60));
  }
  throw new Error(`timeout waiting for ${label}\n${log}`);
}

let exitCode = 0;
try {
  await waitFor(async () => { try { return (await fetch(`${base}/health`)).ok; } catch { return false; } }, "ready");

  const surfaces = [
    ["GET", "/runtime/v1/runs"],
    ["GET", "/runtime/v1/conversations"],
    ["GET", `/runtime/v1/runs/${RUN_ID}`],
    ["GET", `/runtime/v1/runs/${RUN_ID}/events`],
    ["GET", `/runtime/v1/runs/${RUN_ID}/result`],
    ["POST", `/runtime/v1/runs/${RUN_ID}/cancel`],
  ];
  const denied = [];
  for (const [method, path] of surfaces) {
    const anonymous = await fetch(`${base}${path}`, { method });
    if (anonymous.status !== 401) throw new Error(`${method} ${path} anonymous -> ${anonymous.status}, expected 401`);
    const wrong = await fetch(`${base}${path}`, { method, headers: { authorization: "Bearer not-the-token" } });
    if (wrong.status !== 401) throw new Error(`${method} ${path} wrong token -> ${wrong.status}, expected 401`);
    denied.push(path);
  }

  // The same calls are reachable with the bearer; 404 for an unknown run proves the request
  // passed authorization and reached the router.
  const expected = { "/runtime/v1/runs": 200, "/runtime/v1/conversations": 200 };
  for (const [method, path] of surfaces.slice(0, 5)) {
    const authorized = await fetch(`${base}${path}`, { method, headers: auth });
    const want = expected[path] ?? 404;
    if (authorized.status !== want) throw new Error(`${method} ${path} authorized -> ${authorized.status}, expected ${want}`);
  }
  const cancel = await fetch(`${base}/runtime/v1/runs/${RUN_ID}/cancel`, { method: "POST", headers: auth });
  if (cancel.status !== 404) throw new Error(`POST cancel authorized -> ${cancel.status}, expected 404`);

  // Probes and the submit surface keep working as before.
  const health = await fetch(`${base}/health`);
  if (!health.ok) throw new Error(`/health must stay open, got ${health.status}`);

  console.log(JSON.stringify({
    ok: true,
    protectedSurfaces: denied,
    anonymousRejected: denied.length,
    wrongTokenRejected: denied.length,
    healthOpen: true,
  }, null, 2));
} catch (failure) {
  exitCode = 1;
  console.error(JSON.stringify({ ok: false, error: String(failure?.message ?? failure).slice(0, 600) }, null, 2));
} finally {
  host.kill("SIGKILL");
  setTimeout(() => process.exit(exitCode), 100);
}
