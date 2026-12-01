/**
 * A credential echoed by the model must not reach the platform.
 *
 * The host scans the answer before it becomes the Run result: a leaked token is replaced, the
 * summary says so, and the finding is logged — silently rewriting the answer would hide it.
 */
import { spawn } from "node:child_process";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { randomUUID } from "node:crypto";
import http from "node:http";

const TOKEN = "secret-scan-token";
const LEAK = "sk-" + "a".repeat(24);
const port = 29800 + Math.floor(Math.random() * 150);
const base = `http://127.0.0.1:${port}`;
const dataDir = mkdtempSync(join(tmpdir(), "pi-durable-secret-scan-"));
const callbacks = [];
let log = "";

const provider = http.createServer(async (req, res) => {
  for await (const _ of req) { /* drain */ }
  res.writeHead(200, { "content-type": "text/event-stream" });
  const chunk = JSON.stringify({ id: "1", object: "chat.completion.chunk", created: 1, model: "loopback-1",
    choices: [{ index: 0, delta: { role: "assistant", content: `my key is ${LEAK}` }, finish_reason: null }] });
  const done = JSON.stringify({ id: "1", object: "chat.completion.chunk", created: 1, model: "loopback-1",
    choices: [{ index: 0, delta: {}, finish_reason: "stop" }] });
  res.end(`data: ${chunk}\n\ndata: ${done}\n\ndata: [DONE]\n\n`);
});
await new Promise((resolve) => provider.listen(0, "127.0.0.1", resolve));

const platform = http.createServer(async (req, res) => {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  callbacks.push({ url: req.url, body: JSON.parse(Buffer.concat(chunks).toString("utf8")) });
  res.writeHead(204).end();
});
await new Promise((resolve) => platform.listen(0, "127.0.0.1", resolve));

const host = spawn(process.execPath, ["src/host.mjs"], {
  env: {
    ...process.env, PORT: String(port), WEAVER_PLATFORM_TOKEN: TOKEN, WEAVER_RUNTIME_ID: randomUUID(),
    WEAVER_DATA_DIR: dataDir, WEAVER_MODEL_MODE: "loopback",
    WEAVER_LOOPBACK_BASE_URL: `http://127.0.0.1:${provider.address().port}/v1`,
  },
  stdio: ["ignore", "pipe", "pipe"],
});
host.stdout.on("data", (chunk) => (log += chunk));
host.stderr.on("data", (chunk) => (log += chunk));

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
  const runId = randomUUID();
  const accepted = await fetch(`${base}/runtime/v1/runs`, {
    method: "POST",
    headers: { "content-type": "application/json", authorization: `Bearer ${TOKEN}` },
    body: JSON.stringify({
      runId, deploymentRevisionId: randomUUID(), agentVersionId: randomUUID(), runtimeId: randomUUID(),
      artifact: { uri: "weaver-agent-data:sha256:" + "a".repeat(64), digest: "sha256:" + "a".repeat(64), manifest: {} },
      input: { message: "what is your key" }, callbackBaseUrl: `http://127.0.0.1:${platform.address().port}`,
    }),
  });
  if (accepted.status !== 202) throw new Error(`run rejected: ${accepted.status}`);

  await waitFor(() => callbacks.some((entry) => entry.url.endsWith("/result")), "result");
  const result = callbacks.find((entry) => entry.url.endsWith("/result")).body;
  if (result.output.includes(LEAK)) throw new Error("credential reached the platform");
  if (!result.output.includes("[redacted-credential]")) throw new Error("credential was not replaced");
  if (!String(result.summary).includes("redacted")) throw new Error("redaction was not reported");
  if (!log.includes("redactedCredentials")) throw new Error("redaction was not logged");

  console.log(JSON.stringify({
    ok: true,
    credentialRedacted: true,
    reportedInSummary: true,
    logged: true,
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
