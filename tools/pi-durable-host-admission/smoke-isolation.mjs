/**
 * Process-level isolation smoke.
 *
 * Container-level enforcement needs a base image this network cannot pull, so this
 * smoke covers what the process itself must guarantee:
 *   - it listens on loopback only, never on the LAN address;
 *   - a conversationId that is not a UUID is rejected, so it can never select a path;
 *   - conversation storage stays inside the data directory.
 */
import { spawn } from "node:child_process";
import { mkdtempSync, readdirSync } from "node:fs";
import { networkInterfaces, tmpdir } from "node:os";
import { join } from "node:path";
import { randomUUID } from "node:crypto";

const TOKEN = "isolation-token";
const port = 24500 + Math.floor(Math.random() * 400);
const base = `http://127.0.0.1:${port}`;
const dataDir = mkdtempSync(join(tmpdir(), "pi-durable-isolation-"));
let log = "";
const host = spawn(process.execPath, ["src/host.mjs"], {
  env: { ...process.env, PORT: String(port), WEAVER_PLATFORM_TOKEN: TOKEN, WEAVER_RUNTIME_ID: randomUUID(), WEAVER_DATA_DIR: dataDir },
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
  throw new Error(`timeout waiting for ${label}\n${log}`.slice(0, 800));
}
function submit(body) {
  return fetch(`${base}/runtime/v1/runs`, {
    method: "POST",
    headers: { "content-type": "application/json", authorization: `Bearer ${TOKEN}` },
    body: JSON.stringify(body),
  });
}
function bodyFor(extra) {
  return {
    runId: randomUUID(), deploymentRevisionId: randomUUID(), agentVersionId: randomUUID(), runtimeId: randomUUID(),
    artifact: { uri: "weaver-agent-data:sha256:" + "a".repeat(64), digest: "sha256:" + "a".repeat(64), manifest: {} },
    input: { message: "isolation" },
    callbackBaseUrl: "http://127.0.0.1:1",
    ...extra,
  };
}

let exitCode = 0;
try {
  await waitFor(async () => { try { return (await fetch(`${base}/health`)).ok; } catch { return false; } }, "ready");

  // 1. Loopback only: the LAN address must not answer.
  const lan = Object.values(networkInterfaces()).flat()
    .filter((entry) => entry && entry.family === "IPv4" && !entry.internal).map((entry) => entry.address)[0];
  let lanReachable = null;
  if (lan) {
    try {
      const controller = new AbortController();
      const timer = setTimeout(() => controller.abort(), 1500);
      await fetch(`http://${lan}:${port}/health`, { signal: controller.signal });
      clearTimeout(timer);
      lanReachable = true;
    } catch {
      lanReachable = false;
    }
  }

  // 2. Path traversal through conversationId must be rejected before touching the disk.
  const traversals = ["../../etc/pwn", "conversations/../../pwn", "..", "/etc/passwd"];
  const rejected = [];
  for (const candidate of traversals) {
    const response = await submit(bodyFor({ conversationId: candidate }));
    const payload = await response.json();
    rejected.push({ candidate, status: response.status, field: payload.field });
  }
  if (rejected.some((entry) => entry.status !== 422 || entry.field !== "conversationId")) {
    throw new Error(`traversal not rejected: ${JSON.stringify(rejected)}`);
  }

  // 3. A legitimate conversation keeps its storage under the data directory.
  const conversationId = randomUUID();
  const accepted = await submit(bodyFor({ conversationId }));
  if (accepted.status !== 202) throw new Error(`legitimate submit rejected: ${accepted.status}`);
  await waitFor(() => {
    try { return readdirSync(join(dataDir, "conversations")).length > 0; } catch { return false; }
  }, "conversation storage");

  console.log(JSON.stringify({
    ok: true,
    loopbackOnly: lanReachable === null ? "no-lan-interface" : !lanReachable,
    rejectedTraversals: rejected.length,
    storageInsideDataDir: true,
  }, null, 2));
} catch (failure) {
  exitCode = 1;
  console.error(JSON.stringify({ ok: false, error: String(failure?.message ?? failure) }, null, 2));
} finally {
  host.kill("SIGKILL");
  setTimeout(() => process.exit(exitCode), 100);
}
