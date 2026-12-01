/**
 * Submit contract smoke (Weaver -> host direction): posts the committed
 * RunSubmit fixture, requires 202, repeats it to prove the execution identity is
 * stable, and rejects malformed bodies with 422.
 */
import { spawn } from "node:child_process";
import { mkdtempSync, readFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import crypto, { randomUUID } from "node:crypto";

const FIXTURE = "../../tests/fixtures/pi-durable-runtime/run-submit.json";
const TOKEN = "submit-platform-token";
const port = 22000 + Math.floor(Math.random() * 400);
const base = `http://127.0.0.1:${port}`;
const dataDir = mkdtempSync(join(tmpdir(), "pi-durable-submit-"));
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
async function post(bodyText) {
  const res = await fetch(`${base}/runtime/v1/runs`, {
    method: "POST",
    headers: { "content-type": "application/json", authorization: `Bearer ${TOKEN}` },
    body: bodyText,
  });
  return { status: res.status, body: await res.json() };
}

let exitCode = 0;
try {
  await waitFor(async () => { try { return (await fetch(`${base}/health`)).ok; } catch { return false; } }, "ready");
  const fixture = readFileSync(FIXTURE, "utf8");
  const first = await post(fixture);
  if (first.status !== 202) throw new Error(`fixture rejected: ${first.status} ${JSON.stringify(first.body)}`);
  const second = await post(fixture);
  if (second.status !== 202 || second.body.sessionId !== first.body.sessionId) {
    throw new Error(`duplicate submit did not keep the identity: ${JSON.stringify(second.body)}`);
  }

  const cases = [
    ["missing callbackBaseUrl", (() => { const b = JSON.parse(fixture); delete b.callbackBaseUrl; return b; })(), "callbackBaseUrl"],
    ["bad runId", (() => { const b = JSON.parse(fixture); b.runId = "nope"; return b; })(), "runId"],
    ["bad digest", (() => { const b = JSON.parse(fixture); b.artifact.digest = "sha256:short"; return b; })(), "artifact.digest"],
    ["missing input", (() => { const b = JSON.parse(fixture); delete b.input; return b; })(), "input"],
  ];
  for (const [label, body, field] of cases) {
    const result = await post(JSON.stringify(body));
    if (result.status !== 422 || result.body.field !== field) {
      throw new Error(`${label}: expected 422/${field}, got ${result.status}/${result.body.field}`);
    }
  }
  const run2 = JSON.parse(fixture);
  run2.runId = crypto.randomUUID();
  run2.conversationId = crypto.randomUUID();
  const withConversation = await post(JSON.stringify(run2));
  if (withConversation.status !== 202) throw new Error(`conversationId body rejected: ${withConversation.status}`);

  console.log(JSON.stringify({
    ok: true,
    accepted: first.status,
    stableIdentity: first.body.sessionId === second.body.sessionId,
    conversationIdAccepted: withConversation.status,
    rejected: cases.length,
  }, null, 2));
} catch (failure) {
  exitCode = 1;
  console.error(JSON.stringify({ ok: false, error: String(failure?.message ?? failure) }, null, 2));
} finally {
  host.kill("SIGKILL");
  setTimeout(() => process.exit(exitCode), 100);
}
