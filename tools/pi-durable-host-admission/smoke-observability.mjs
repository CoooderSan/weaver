/**
 * Observability smoke: a run is visible while in flight, survives a restart in
 * the operator view, and the conversation summary reports its storage.
 */
import http from "node:http";
import { spawn } from "node:child_process";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { randomUUID } from "node:crypto";

const TOKEN = "observe-token";
const RUNTIME_ID = randomUUID();
const CONVERSATION = randomUUID();
const RUN_ID = randomUUID();
const dataDir = mkdtempSync(join(tmpdir(), "pi-durable-observe-"));
const state = { result: null };

const callback = http.createServer(async (req, res) => {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const body = JSON.parse(Buffer.concat(chunks).toString("utf8"));
  if (req.url.endsWith("/result")) state.result = body;
  res.writeHead(200).end("{}");
});
await new Promise((resolve) => callback.listen(0, "127.0.0.1", resolve));
const callbackBaseUrl = `http://127.0.0.1:${callback.address().port}`;

const port = 24000 + Math.floor(Math.random() * 400);
const base = `http://127.0.0.1:${port}`;
const env = {
  ...process.env, PORT: String(port), WEAVER_PLATFORM_TOKEN: TOKEN,
  WEAVER_RUNTIME_ID: RUNTIME_ID, WEAVER_DATA_DIR: dataDir,
  WEAVER_FAUX_DELAY_MS: "2500",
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
  throw new Error(`timeout waiting for ${label}\nlog:\n${log}`.slice(0, 1200));
}
async function healthy() {
  try { return (await fetch(`${base}/health`)).ok; } catch { return false; }
}
async function json(path) {
  // The runtime surface requires the platform bearer, including reads.
  const response = await fetch(`${base}${path}`, { headers: { authorization: `Bearer ${TOKEN}` } });
  if (!response.ok) throw new Error(`GET ${path} -> ${response.status}`);
  return response.json();
}

let exitCode = 0;
let host = startHost();
try {
  await waitFor(healthy, "ready");
  const accepted = await fetch(`${base}/runtime/v1/runs`, {
    method: "POST",
    headers: { "content-type": "application/json", authorization: `Bearer ${TOKEN}` },
    body: JSON.stringify({
      runId: RUN_ID, deploymentRevisionId: randomUUID(), agentVersionId: randomUUID(), runtimeId: RUNTIME_ID,
      artifact: { uri: "weaver-agent-data:sha256:" + "a".repeat(64), digest: "sha256:" + "a".repeat(64), manifest: {} },
      conversationId: CONVERSATION,
      input: { message: "observe me" },
      callbackBaseUrl,
    }),
  });
  if (accepted.status !== 202) throw new Error(`submit ${accepted.status}`);

  // In flight: the operator view must already show it.
  await waitFor(async () => {
    const listed = await json("/runtime/v1/runs");
    return (listed.runs ?? []).some((run) => run.runId === RUN_ID && run.status === "running");
  }, "running run in the list");

  host.kill("SIGKILL");
  await new Promise((resolve) => setTimeout(resolve, 300));
  host = startHost();
  await waitFor(healthy, "restarted ready");

  const afterRestart = await json("/runtime/v1/runs");
  const recovered = (afterRestart.runs ?? []).find((run) => run.runId === RUN_ID);
  if (!recovered) throw new Error("run disappeared from the operator view after restart");
  if (recovered.conversationId !== CONVERSATION) throw new Error(`wrong conversation: ${recovered.conversationId}`);

  await waitFor(() => state.result !== null, "terminal result", 60000);
  const finalRun = (await json("/runtime/v1/runs")).runs.find((run) => run.runId === RUN_ID);
  if (finalRun.status !== "succeeded") throw new Error(`final status ${finalRun.status}`);
  if (finalRun.resumed !== true) throw new Error("run was not marked as resumed");

  const conversations = await json("/runtime/v1/conversations");
  const summary = (conversations.conversations ?? []).find((entry) => entry.conversationId === CONVERSATION);
  if (!summary) throw new Error("conversation missing from the summary");
  if (summary.runs !== 1) throw new Error(`expected 1 run, got ${summary.runs}`);
  if (!summary.storage?.present || summary.storage.bytes <= 0) throw new Error("conversation storage was not reported");

  console.log(JSON.stringify({
    ok: true,
    visibleInFlight: true,
    visibleAfterRestart: true,
    finalStatus: finalRun.status,
    resumed: finalRun.resumed,
    conversationRuns: summary.runs,
    storageBytes: summary.storage.bytes,
  }, null, 2));
} catch (failure) {
  exitCode = 1;
  console.error(JSON.stringify({ ok: false, error: String(failure?.message ?? failure) }, null, 2));
} finally {
  host.kill("SIGKILL");
  callback.close();
  setTimeout(() => process.exit(exitCode), 100);
}
