/**
 * Multi-turn smoke: two Runs share one conversationId, so the host opens the
 * same pi-durable storage and the second turn must see the first transcript.
 * The faux provider answers with the user-turn count and dumps each request.
 */
import http from "node:http";
import { spawn } from "node:child_process";
import { mkdtempSync, readdirSync, readFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { randomUUID } from "node:crypto";

const TOKEN = "multiturn-platform-token";
const RUNTIME_ID = randomUUID();
const CONVERSATION = randomUUID();
const dataDir = mkdtempSync(join(tmpdir(), "pi-durable-multiturn-"));
const transcriptDir = mkdtempSync(join(tmpdir(), "pi-durable-transcript-"));
const runs = new Map();
const completed = [];

const callback = http.createServer(async (req, res) => {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const body = JSON.parse(Buffer.concat(chunks).toString("utf8"));
  if (req.url.endsWith("/result")) {
    const runId = req.url.split("/")[4];
    runs.get(runId).result = body;
    completed.push(body);
  }
  res.writeHead(200).end("{}");
});
await new Promise((resolve) => callback.listen(0, "127.0.0.1", resolve));
const callbackBaseUrl = `http://127.0.0.1:${callback.address().port}`;

const port = 22500 + Math.floor(Math.random() * 400);
const base = `http://127.0.0.1:${port}`;
let log = "";
const host = spawn(process.execPath, ["src/host.mjs"], {
  env: {
    ...process.env, PORT: String(port), WEAVER_PLATFORM_TOKEN: TOKEN,
    WEAVER_RUNTIME_ID: RUNTIME_ID, WEAVER_DATA_DIR: dataDir,
    WEAVER_MODEL_MODE: "transcript", WEAVER_FAUX_TRANSCRIPT_DIR: transcriptDir,
  },
  stdio: ["ignore", "pipe", "pipe"],
});
host.stdout.on("data", (chunk) => (log += chunk));
host.stderr.on("data", (chunk) => (log += chunk));

async function waitFor(predicate, label, timeoutMs = 30000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (await predicate()) return;
    await new Promise((resolve) => setTimeout(resolve, 100));
  }
  throw new Error(`timeout waiting for ${label}\nlog:\n${log}`.slice(0, 1200));
}

async function submit(message) {
  const runId = randomUUID();
  runs.set(runId, { result: null });
  const res = await fetch(`${base}/runtime/v1/runs`, {
    method: "POST",
    headers: { "content-type": "application/json", authorization: `Bearer ${TOKEN}` },
    body: JSON.stringify({
      runId,
      deploymentRevisionId: randomUUID(),
      agentVersionId: randomUUID(),
      runtimeId: RUNTIME_ID,
      artifact: { uri: "weaver-agent-data:sha256:" + "a".repeat(64), digest: "sha256:" + "a".repeat(64), manifest: {} },
      input: { message, conversationId: CONVERSATION },
      callbackBaseUrl,
    }),
  });
  if (res.status !== 202) throw new Error(`submit failed: ${res.status}`);
  await waitFor(() => runs.get(runId).result !== null, `result for "${message}"`);
  return runs.get(runId).result;
}

let exitCode = 0;
try {
  await waitFor(async () => { try { return (await fetch(`${base}/health`)).ok; } catch { return false; } }, "ready");
  const first = await submit("turn one");
  const second = await submit("turn two");

  if (first.output !== "answer-1") throw new Error(`expected answer-1, got ${first.output}`);
  if (second.output !== "answer-2") throw new Error(`expected answer-2 (context carried), got ${second.output}`);

  const files = readdirSync(transcriptDir);
  if (files.length !== 2) throw new Error(`expected 2 model calls, got ${files.length}`);
  const contexts = files.map((file) => readFileSync(join(transcriptDir, file), "utf8"));
  const secondContext = contexts.find((text) => text.includes("turn two"));
  if (!secondContext) throw new Error("no model call included the second turn");
  if (!secondContext.includes("turn one")) throw new Error("second turn did not include the first user message");
  if (!secondContext.includes("answer-1")) throw new Error("second turn did not include the first answer");

  console.log(JSON.stringify({
    ok: true,
    firstOutput: first.output,
    secondOutput: second.output,
    modelCalls: files.length,
    contextCarried: true,
  }, null, 2));
} catch (failure) {
  exitCode = 1;
  console.error(JSON.stringify({ ok: false, error: String(failure?.message ?? failure) }, null, 2));
} finally {
  host.kill("SIGKILL");
  callback.close();
  setTimeout(() => process.exit(exitCode), 100);
}
