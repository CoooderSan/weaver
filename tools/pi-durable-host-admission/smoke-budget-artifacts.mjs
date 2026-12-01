/**
 * The admitted policy bounds a Run, and the Run's workspace is what it produced.
 *
 * Both were ignored: a slow model could run forever, and every result reported `artifacts: []`
 * so the platform never learned what the agent wrote.
 */
import { spawn } from "node:child_process";
import { mkdtempSync, mkdirSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { randomUUID } from "node:crypto";
import http from "node:http";
import { canonicalJson, digestOf } from "./src/agent.mjs";

const TOKEN = "budget-token";
const RELEASE = "sha256:" + "b".repeat(64);
const COMPOSITION = "budget-composition";
const port = 29900 + Math.floor(Math.random() * 90);
const base = `http://127.0.0.1:${port}`;
const dataDir = mkdtempSync(join(tmpdir(), "pi-durable-budget-"));
const callbacks = [];
const modelRequests = [];
let log = "";
let delayMs = 2_000;

const provider = http.createServer(async (req, res) => {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  try { modelRequests.push(JSON.parse(Buffer.concat(chunks).toString("utf8"))); } catch { /* ignore */ }
  await new Promise((resolve) => setTimeout(resolve, delayMs));
  res.writeHead(200, { "content-type": "text/event-stream" });
  const chunk = JSON.stringify({ id: "1", object: "chat.completion.chunk", created: 1, model: "loopback-1",
    choices: [{ index: 0, delta: { role: "assistant", content: "done" }, finish_reason: null }] });
  const stop = JSON.stringify({ id: "1", object: "chat.completion.chunk", created: 1, model: "loopback-1",
    choices: [{ index: 0, delta: {}, finish_reason: "stop" }] });
  res.end(`data: ${chunk}\n\ndata: ${stop}\n\ndata: [DONE]\n\n`);
});
await new Promise((resolve) => provider.listen(0, "127.0.0.1", resolve));

const platform = http.createServer(async (req, res) => {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  callbacks.push({ url: req.url, body: JSON.parse(Buffer.concat(chunks).toString("utf8")) });
  res.writeHead(204).end();
});
await new Promise((resolve) => platform.listen(0, "127.0.0.1", resolve));

const runtimeId = randomUUID();
const host = spawn(process.execPath, ["src/host.mjs"], {
  env: {
    ...process.env, PORT: String(port), WEAVER_PLATFORM_TOKEN: TOKEN, WEAVER_RUNTIME_ID: runtimeId,
    WEAVER_DATA_DIR: dataDir, WEAVER_MODEL_MODE: "loopback",
    WEAVER_LOOPBACK_BASE_URL: `http://127.0.0.1:${provider.address().port}/v1`,
    WEAVER_RUNTIME_RELEASE_DIGEST: RELEASE, WEAVER_COMPOSITION_ID: COMPOSITION,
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
  throw new Error(`timeout waiting for ${label}\n${log}`);
}
const auth = { "content-type": "application/json", authorization: `Bearer ${TOKEN}` };

async function admit(timeoutMs, maxOutputTokens = 128) {
  const catalog = await (await fetch(`${base}/runtime/v1/catalog`, { headers: { authorization: `Bearer ${TOKEN}` } })).json();
  const document = { schemaVersion: 1, kind: "agent-data", runtimeReleaseDigest: RELEASE, compositionId: COMPOSITION,
    prompt: "answer", tools: [], inputSchema: { type: "object" }, outputSchema: { type: "object" } };
  const digest = digestOf(document);
  const revisionId = randomUUID();
  const bundle = {
    schemaVersion: 1, runtimeId, deploymentRevisionId: revisionId, agentVersionId: randomUUID(),
    artifact: { uri: "weaver-agent-data:" + digest, digest,
      manifest: { schemaVersion: 1, kind: "agent-data", runtimeReleaseDigest: RELEASE, compositionId: COMPOSITION } },
    artifactDocumentCanonical: canonicalJson(document), runtimeReleaseDigest: RELEASE, compositionId: COMPOSITION,
    policy: { policyId: "budget", policyVersion: 1, timeoutMs, maxOutputTokens },
    expectedHostStateLineageId: catalog.hostStateLineageId, requestDigest: "sha256:" + "d".repeat(64),
  };
  const response = await fetch(`${base}/runtime/v1/admission`, { method: "POST", headers: auth, body: JSON.stringify(bundle) });
  if (response.status !== 200) throw new Error(`admission failed: ${response.status}`);
  return revisionId;
}

let exitCode = 0;
try {
  await waitFor(async () => { try { return (await fetch(`${base}/health`)).ok; } catch { return false; } }, "ready");

  // 1. A Run that outlives its policy fails instead of running forever.
  const slowRevision = await admit(300);
  const slowRun = randomUUID();
  const accepted = await fetch(`${base}/runtime/v1/runs`, {
    method: "POST", headers: auth,
    body: JSON.stringify({ runId: slowRun, deploymentRevisionId: slowRevision, agentVersionId: randomUUID(),
      runtimeId, artifact: { uri: "weaver-agent-data:" + "a".repeat(64), digest: "sha256:" + "a".repeat(64), manifest: {} },
      input: {}, callbackBaseUrl: `http://127.0.0.1:${platform.address().port}` }),
  });
  if (accepted.status !== 202) throw new Error(`run rejected: ${accepted.status}`);
  await waitFor(() => callbacks.some((entry) => entry.url.includes(slowRun) && entry.url.endsWith("/result")), "budget result");
  const slow = callbacks.find((entry) => entry.url.includes(slowRun) && entry.url.endsWith("/result")).body;
  if (slow.outcome !== "failed") throw new Error(`budget run produced ${slow.outcome}`);
  if (!String(slow.summary).includes("run-budget-exceeded")) throw new Error(`budget reason missing: ${slow.summary}`);

  // 2. A fast Run reports the files in its workspace as artifacts.
  delayMs = 10;
  const fastRevision = await admit(30_000, 64);
  const fastRun = randomUUID();
  const workspace = join(dataDir, "workspaces", fastRun);
  mkdirSync(workspace, { recursive: true });
  writeFileSync(join(workspace, "report.md"), "# result");
  await fetch(`${base}/runtime/v1/runs`, {
    method: "POST", headers: auth,
    body: JSON.stringify({ runId: fastRun, deploymentRevisionId: fastRevision, agentVersionId: randomUUID(),
      runtimeId, artifact: { uri: "weaver-agent-data:" + "a".repeat(64), digest: "sha256:" + "a".repeat(64), manifest: {} },
      input: {}, callbackBaseUrl: `http://127.0.0.1:${platform.address().port}` }),
  });
  await waitFor(() => callbacks.some((entry) => entry.url.includes(fastRun) && entry.url.endsWith("/result")), "artifact result");
  const fast = callbacks.find((entry) => entry.url.includes(fastRun) && entry.url.endsWith("/result")).body;
  if (fast.outcome !== "succeeded") throw new Error(`fast run produced ${fast.outcome}: ${fast.summary}`);
  if (!Array.isArray(fast.artifacts) || fast.artifacts.length !== 1) throw new Error(`artifacts missing: ${JSON.stringify(fast.artifacts)}`);
  if (fast.artifacts[0].name !== "report.md" || !fast.artifacts[0].digest.startsWith("sha256:")) {
    throw new Error(`artifact shape wrong: ${JSON.stringify(fast.artifacts[0])}`);
  }

  // The admitted cap must reach the provider request, not only the admission receipt.
  const capped = modelRequests.at(-1);
  const sent = capped?.max_tokens ?? capped?.max_output_tokens ?? capped?.max_completion_tokens;
  if (Number(sent) !== 64) throw new Error(`max tokens not enforced on the request: ${sent}`);

  console.log(JSON.stringify({
    ok: true,
    budgetEnforced: true,
    tokenCapOnRequest: sent,
    artifactsCaptured: fast.artifacts.length,
    artifactName: fast.artifacts[0].name,
  }, null, 2));
} catch (failure) {
  exitCode = 1;
  console.error(JSON.stringify({ ok: false, error: String(failure?.message ?? failure).slice(0, 600) }, null, 2));
} finally {
  host.kill("SIGKILL");
  provider.close();
  platform.close();
  setTimeout(() => process.exit(exitCode), 100);
}
