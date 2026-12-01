/**
 * Acceptance item 1 of the proposal, with a real model: two turns on one
 * conversationId. The client sends only the new message, yet the second answer
 * must contain a fact stated in the first turn.
 *
 * Requires DEEPSEEK_API_KEY.
 */
import http from "node:http";
import { spawn } from "node:child_process";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { randomUUID } from "node:crypto";

if (!process.env.DEEPSEEK_API_KEY) throw new Error("DEEPSEEK_API_KEY is required");

const TOKEN = "real-multiturn-token";
const RUNTIME_ID = randomUUID();
const CONVERSATION = randomUUID();
const CODE_WORD = `ORCHID-${Math.floor(Math.random() * 9000 + 1000)}`;
const dataDir = mkdtempSync(join(tmpdir(), "pi-durable-real-mt-"));
const runs = new Map();
let log = "";

const callback = http.createServer(async (req, res) => {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const body = JSON.parse(Buffer.concat(chunks).toString("utf8"));
  if (req.url.endsWith("/result")) {
    const runId = req.url.split("/")[4];
    if (runs.has(runId)) runs.get(runId).result = body;
  }
  res.writeHead(200).end("{}");
});
await new Promise((resolve) => callback.listen(0, "127.0.0.1", resolve));

const port = 25500 + Math.floor(Math.random() * 400);
const base = `http://127.0.0.1:${port}`;
let host;
let exitCode = 0;
try {
  host = spawn(process.execPath, ["src/host.mjs"], {
    env: {
      ...process.env, PORT: String(port), WEAVER_PLATFORM_TOKEN: TOKEN,
      WEAVER_RUNTIME_ID: RUNTIME_ID, WEAVER_DATA_DIR: dataDir,
      WEAVER_MODEL_MODE: "real", WEAVER_MODEL_ID: process.env.WEAVER_MODEL_ID ?? "deepseek-flash",
    },
    stdio: ["ignore", "pipe", "pipe"],
  });
  host.stdout.on("data", (chunk) => (log += chunk));
  host.stderr.on("data", (chunk) => (log += chunk));

  const deadline = Date.now() + 20000;
  while (Date.now() < deadline) {
    try { if ((await fetch(`${base}/health`)).ok) break; } catch { /* starting */ }
    await new Promise((resolve) => setTimeout(resolve, 200));
  }

  async function turn(message) {
    const runId = randomUUID();
    runs.set(runId, { result: null });
    const accepted = await fetch(`${base}/runtime/v1/runs`, {
      method: "POST",
      headers: { "content-type": "application/json", authorization: `Bearer ${TOKEN}` },
      body: JSON.stringify({
        runId,
        deploymentRevisionId: randomUUID(),
        agentVersionId: randomUUID(),
        runtimeId: RUNTIME_ID,
        artifact: { uri: "weaver-agent-data:sha256:" + "a".repeat(64), digest: "sha256:" + "a".repeat(64), manifest: {} },
        conversationId: CONVERSATION,
        // Only the new message: the client never re-sends history.
        input: { message },
        callbackBaseUrl: `http://127.0.0.1:${callback.address().port}`,
      }),
    });
    if (accepted.status !== 202) throw new Error(`submit rejected: ${accepted.status}`);
    const settleBy = Date.now() + 120000;
    while (Date.now() < settleBy && runs.get(runId).result === null) {
      await new Promise((resolve) => setTimeout(resolve, 400));
    }
    const result = runs.get(runId).result;
    if (result === null) throw new Error(`turn did not settle\n${log.slice(-800)}`);
    if (result.outcome !== "succeeded") throw new Error(`turn failed: ${JSON.stringify(result).slice(0, 300)}`);
    return result;
  }

  const first = await turn(`Remember this code word: ${CODE_WORD}. Reply with just: stored`);
  const second = await turn("What was the code word I asked you to remember? Reply with just the word.");

  const answer = String(second.output ?? "");
  if (!answer.includes(CODE_WORD)) {
    throw new Error(`turn 2 did not recall the fact (got ${JSON.stringify(answer.slice(0, 200))})`);
  }
  if (!second.usage || second.usage.outputTokens <= 0) {
    throw new Error(`the result carries no model usage: ${JSON.stringify(second.usage)}`);
  }
  console.log(JSON.stringify({
    ok: true,
    model: process.env.WEAVER_MODEL_ID ?? "deepseek-flash",
    usage: second.usage,
    conversationId: CONVERSATION,
    turn1: String(first.output ?? "").slice(0, 80),
    turn2: answer.slice(0, 120),
    recalledAcrossTurns: true,
    historyResentByClient: false,
  }, null, 2));
} catch (failure) {
  exitCode = 1;
  console.error(JSON.stringify({ ok: false, error: String(failure?.message ?? failure).slice(0, 600) }, null, 2));
} finally {
  host?.kill("SIGKILL");
  callback.close();
  setTimeout(() => process.exit(exitCode), 200);
}
