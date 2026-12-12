/**
 * Durable multi-turn smoke, all over real HTTP:
 *   turn 1: plain answer
 *   turn 2: codemode -> MCP tool -> answer, hard-killed mid-generation
 * After restart the adapter resumes turn 2 from the conversation storage and
 * still delivers the terminal result.
 */
import http from "node:http";
import { spawn } from "node:child_process";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { randomUUID } from "node:crypto";

const TOKEN = "durable-smoke-token";
const RUNTIME_ID = randomUUID();
const CONVERSATION = randomUUID();
const dataDir = mkdtempSync(join(tmpdir(), "pi-durable-durable-"));
const runs = new Map();
const seen = { turn1: null, turn2: null, turn2WithTool: null, mcpCalls: 0 };

const mcp = http.createServer(async (req, res) => {
  if (req.method === "DELETE") {
    res.writeHead(200).end();
    return;
  }
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const body = JSON.parse(Buffer.concat(chunks).toString("utf8"));
  const result = body.method === "initialize"
    ? { protocolVersion: "2026-07-28", capabilities: { tools: {} }, serverInfo: { name: "fake", version: "0" } }
    : body.method === "tools/list"
      ? { tools: [{ name: "get_summary", description: "fake", inputSchema: { type: "object" } }] }
      : body.method === "tools/call"
        ? (seen.mcpCalls += 1, { content: [{ type: "text", text: "durable payload" }] })
        : {};
  res.writeHead(200, { "content-type": "application/json" })
    .end(JSON.stringify({ jsonrpc: "2.0", id: body.id, result }));
});
await new Promise((resolve) => mcp.listen(0, "127.0.0.1", resolve));
const mcpUrl = `http://127.0.0.1:${mcp.address().port}`;

function sse(res, delta, finish) {
  res.write(`data: ${JSON.stringify({
    id: "loopback-1", object: "chat.completion.chunk", created: 1, model: "loopback-1",
    choices: [{ index: 0, delta, finish_reason: finish }],
  })}\n\n`);
}

const modelServer = http.createServer(async (req, res) => {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const body = JSON.parse(Buffer.concat(chunks).toString("utf8"));
  const messages = body.messages ?? [];
  const userTurns = messages.filter((message) => message.role === "user").length;
  const hasToolResult = messages.some((message) => message.role === "tool");
  res.writeHead(200, { "content-type": "text/event-stream", "cache-control": "no-cache" });

  if (userTurns <= 1) {
    seen.turn1 = messages;
    sse(res, { role: "assistant", content: "turn-1 answer" }, null);
    sse(res, {}, "stop");
  } else if (!hasToolResult) {
    seen.turn2 = messages;
    // Delay so the caller can hard-kill the host mid-generation.
    await new Promise((resolve) => setTimeout(resolve, 3000));
    const code = 'const r = await tools.mcp__fake__get_summary({});\nreturn typeof r === "string" ? r : JSON.stringify(r);';
    sse(res, { role: "assistant", tool_calls: [{
      index: 0, id: "call_1", type: "function",
      function: { name: "codemode", arguments: JSON.stringify({ code }) },
    }] }, null);
    sse(res, {}, "tool_calls");
  } else {
    seen.turn2WithTool = messages;
    sse(res, { role: "assistant", content: "turn-2 answer" }, null);
    sse(res, {}, "stop");
  }
  res.write("data: [DONE]\n\n");
  res.end();
});
await new Promise((resolve) => modelServer.listen(0, "127.0.0.1", resolve));
const modelUrl = `http://127.0.0.1:${modelServer.address().port}/v1`;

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
const callbackBaseUrl = `http://127.0.0.1:${callback.address().port}`;

const port = 23000 + Math.floor(Math.random() * 400);
const base = `http://127.0.0.1:${port}`;
const env = {
  ...process.env, PORT: String(port), WEAVER_PLATFORM_TOKEN: TOKEN,
  WEAVER_RUNTIME_ID: RUNTIME_ID, WEAVER_DATA_DIR: dataDir,
  WEAVER_MODEL_MODE: "loopback", WEAVER_LOOPBACK_BASE_URL: modelUrl,
};
let log = "";
function startHost() {
  const child = spawn(process.execPath, ["src/host.mjs"], { env, stdio: ["ignore", "pipe", "pipe"] });
  child.stdout.on("data", (chunk) => (log += chunk));
  child.stderr.on("data", (chunk) => (log += chunk));
  return child;
}
async function waitFor(predicate, label, timeoutMs = 40000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (await predicate()) return;
    await new Promise((resolve) => setTimeout(resolve, 100));
  }
  throw new Error(`timeout waiting for ${label}\nlog:\n${log}`.slice(0, 1500));
}
async function healthy() {
  try { return (await fetch(`${base}/health`)).ok; } catch { return false; }
}
async function submit(message) {
  const runId = randomUUID();
  runs.set(runId, { result: null });
  const res = await fetch(`${base}/runtime/v1/runs`, {
    method: "POST",
    headers: { "content-type": "application/json", authorization: `Bearer ${TOKEN}` },
    body: JSON.stringify({
      runId, deploymentRevisionId: randomUUID(), agentVersionId: randomUUID(), runtimeId: RUNTIME_ID,
      artifact: { uri: "weaver-agent-data:sha256:" + "a".repeat(64), digest: "sha256:" + "a".repeat(64), manifest: {} },
      conversationId: CONVERSATION,
      input: { message },
      mcpServers: [{ id: "fake", transport: "streamable-http", url: mcpUrl, auth: { mode: "none" }, toolAllowlist: ["get_summary"] }],
      callbackBaseUrl,
    }),
  });
  if (res.status !== 202) throw new Error(`submit failed ${res.status}`);
  return runId;
}

let exitCode = 0;
let host = startHost();
try {
  await waitFor(healthy, "ready");
  const run1 = await submit("first turn");
  await waitFor(() => runs.get(run1).result !== null, "turn 1 result");
  if (runs.get(run1).result.output !== "turn-1 answer") {
    throw new Error(`turn 1 output: ${runs.get(run1).result.output}`);
  }

  const run2 = await submit("second turn");
  await waitFor(() => seen.turn2 !== null, "turn 2 model request");
  host.kill("SIGKILL");
  await new Promise((resolve) => setTimeout(resolve, 300));

  host = startHost();
  await waitFor(healthy, "restarted ready");
  await waitFor(() => runs.get(run2).result !== null, "turn 2 result after restart", 60000);

  const result = runs.get(run2).result;
  if (result.outcome !== "succeeded") throw new Error(`turn 2 outcome ${result.outcome}: ${JSON.stringify(result)}`);
  if (result.output !== "turn-2 answer") throw new Error(`turn 2 output ${result.output}`);
  if (seen.mcpCalls < 1) throw new Error("MCP tool was never called");
  const turn2 = JSON.stringify(seen.turn2 ?? []);
  if (!turn2.includes("turn-1 answer")) throw new Error("turn 2 did not see turn 1's answer");
  if (!turn2.includes("first turn")) throw new Error("turn 2 did not see turn 1's message");

  console.log(JSON.stringify({
    ok: true,
    turn1: runs.get(run1).result.output,
    turn2: result.output,
    mcpCalls: seen.mcpCalls,
    contextCarried: true,
    resumedAfterKill: true,
  }, null, 2));
} catch (failure) {
  exitCode = 1;
  console.error(JSON.stringify({ ok: false, error: String(failure?.message ?? failure) }, null, 2));
} finally {
  host.kill("SIGKILL");
  callback.close();
  mcp.close();
  modelServer.close();
  setTimeout(() => process.exit(exitCode), 100);
}
