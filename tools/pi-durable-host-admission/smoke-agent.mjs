/**
 * A Run executes the admitted agent, not just the model.
 *
 * The host must turn the agent document's prompt into the conversation instructions and refuse
 * a document that does not hash to the admitted artifact digest. The assertion is on the real
 * model request captured by the loopback provider: the prompt text only appears there when the
 * agent was actually loaded.
 */
import { spawn } from "node:child_process";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { randomUUID } from "node:crypto";
import http from "node:http";
import { admittedAgent, canonicalJson, digestOf } from "./src/agent.mjs";

const TOKEN = "agent-smoke-token";
const MARKER = "AGENT-SMOKE-MARKER-42";
const port = 28000 + Math.floor(Math.random() * 400);
const base = `http://127.0.0.1:${port}`;
const dataDir = mkdtempSync(join(tmpdir(), "pi-durable-agent-"));
const requests = [];

const document = {
  schemaVersion: 1,
  kind: "agent-data",
  runtimeReleaseDigest: "sha256:" + "b".repeat(64),
  compositionId: "smoke-composition",
  prompt: `Always include the token ${MARKER} in every answer.`,
  tools: [],
  inputSchema: { type: "object", properties: { message: { type: "string" } }, required: ["message"],
    additionalProperties: false },
  outputSchema: { type: "object", properties: {}, required: [], additionalProperties: false },
};
const canonical = canonicalJson(document);
const digest = digestOf(document);

// Loopback OpenAI-compatible provider: captures the request the model actually receives.
const provider = http.createServer(async (req, res) => {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  requests.push(JSON.parse(Buffer.concat(chunks).toString("utf8")));
  res.writeHead(200, { "content-type": "text/event-stream" });
  res.write(`data: ${JSON.stringify({ id: "1", object: "chat.completion.chunk", created: 1, model: "loopback-1",
    choices: [{ index: 0, delta: { role: "assistant", content: "agent answer" }, finish_reason: null }] })}\n\n`);
  res.write(`data: ${JSON.stringify({ id: "1", object: "chat.completion.chunk", created: 1, model: "loopback-1",
    choices: [{ index: 0, delta: {}, finish_reason: "stop" }] })}\n\n`);
  res.end("data: [DONE]\n\n");
});
await new Promise((resolve) => provider.listen(0, "127.0.0.1", resolve));
const providerUrl = `http://127.0.0.1:${provider.address().port}/v1`;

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
    WEAVER_DATA_DIR: dataDir, WEAVER_MODEL_MODE: "loopback", WEAVER_LOOPBACK_BASE_URL: providerUrl,
  },
  stdio: ["ignore", "pipe", "pipe"],
});
let log = "";
host.stdout.on("data", (chunk) => (log += chunk));
host.stderr.on("data", (chunk) => (log += chunk));

const submitted = (agent) => ({
  runId: randomUUID(), deploymentRevisionId: randomUUID(), agentVersionId: randomUUID(), runtimeId: randomUUID(),
  artifact: { uri: "weaver-agent-data:" + digest, digest, manifest: { schemaVersion: 1, kind: "agent-data",
    runtimeReleaseDigest: document.runtimeReleaseDigest, compositionId: document.compositionId } },
  input: { message: "hello" },
  callbackBaseUrl: callbackBase,
  ...(agent ? { agent } : {}),
});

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

  // 1. A Run carrying the admitted agent reaches the model with the agent's prompt.
  const accepted = await fetch(`${base}/runtime/v1/runs`, {
    method: "POST",
    headers: { "content-type": "application/json", authorization: `Bearer ${TOKEN}` },
    body: JSON.stringify(submitted({ documentCanonical: canonical })),
  });
  if (accepted.status !== 202) throw new Error(`agent run rejected: ${accepted.status}`);
  await waitFor(() => requests.length > 0, "model request");
  const firstRequest = JSON.stringify(requests[0]);
  if (!firstRequest.includes(MARKER)) throw new Error("agent prompt never reached the model request");

  // 2. A document that does not hash to the admitted digest is refused, not executed.
  const tampered = canonical.replace(MARKER, "TAMPERED-MARKER-99");
  const tamperedBody = submitted({ documentCanonical: tampered });
  const refused = await fetch(`${base}/runtime/v1/runs`, {
    method: "POST",
    headers: { "content-type": "application/json", authorization: `Bearer ${TOKEN}` },
    body: JSON.stringify(tamperedBody),
  });
  if (refused.status === 202) {
    // Accepted asynchronously, so the failure must surface as a failed Run — never as an answer,
    // and never as a model call with the tampered prompt.
    await waitFor(() => callbacks.some((entry) => entry.url.includes(tamperedBody.runId)
      && entry.url.endsWith("/result")), "tampered run result");
    const failed = callbacks.find((entry) => entry.url.includes(tamperedBody.runId)
      && entry.url.endsWith("/result"));
    if (failed.body.outcome !== "failed") throw new Error(`tampered agent produced ${failed.body.outcome}`);
    if (requests.length !== 1) throw new Error("tampered agent still reached the model");
  } else if (refused.status !== 422) {
    throw new Error(`unexpected status for tampered agent: ${refused.status}`);
  }

  // 3. A Run without an agent still works (one-shot behaviour is unchanged).
  const plain = await fetch(`${base}/runtime/v1/runs`, {
    method: "POST",
    headers: { "content-type": "application/json", authorization: `Bearer ${TOKEN}` },
    body: JSON.stringify(submitted(null)),
  });
  if (plain.status !== 202) throw new Error(`plain run rejected: ${plain.status}`);

  console.log(JSON.stringify({
    ok: true,
    agentPromptReachedModel: true,
    tamperedDocumentRefused: true,
    plainRunStillWorks: true,
    modelRequests: requests.length,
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
