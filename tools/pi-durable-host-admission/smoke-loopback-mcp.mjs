/**
 * Loopback + MCP smoke: the local OpenAI-compatible server emits a real
 * `codemode` tool call over SSE, the script reaches a bridged MCP tool, and the
 * next request returns the final answer. This covers the network provider path
 * and the tool round trip together, without a vendor credential.
 */
import http from "node:http";
import { spawn } from "node:child_process";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { randomUUID } from "node:crypto";

const TOKEN = "smoke-platform-token";
const RUNTIME_ID = randomUUID();
const RUN_ID = randomUUID();
const dataDir = mkdtempSync(join(tmpdir(), "pi-durable-loopback-mcp-"));
const received = { events: [], result: null, mcpCalls: 0, modelRequests: 0, sawToolResult: false };

const mcp = http.createServer(async (req, res) => {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const body = JSON.parse(Buffer.concat(chunks).toString("utf8"));
  const result = body.method === "initialize"
    ? { protocolVersion: "2026-07-28", capabilities: { tools: {} }, serverInfo: { name: "fake", version: "0" } }
    : body.method === "tools/list"
      ? { tools: [{ name: "get_summary", description: "fake", inputSchema: { type: "object" } }] }
      : body.method === "tools/call"
        ? (received.mcpCalls += 1, { content: [{ type: "text", text: "mcp over the wire" }] })
        : {};
  res.writeHead(200, { "content-type": "application/json" })
    .end(JSON.stringify({ jsonrpc: "2.0", id: body.id, result }));
});
await new Promise((resolve) => mcp.listen(0, "127.0.0.1", resolve));
const mcpUrl = `http://127.0.0.1:${mcp.address().port}`;

// Stateful OpenAI-compatible SSE: first turn asks for codemode, then answers.
const modelServer = http.createServer(async (req, res) => {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const body = JSON.parse(Buffer.concat(chunks).toString("utf8"));
  received.modelRequests += 1;
  const sawTool = (body.messages ?? []).some((message) => message.role === "tool");
  received.sawToolResult = received.sawToolResult || sawTool;
  res.writeHead(200, { "content-type": "text/event-stream", "cache-control": "no-cache" });
  const chunk = (delta, finish) => `data: ${JSON.stringify({
    id: "loopback-1", object: "chat.completion.chunk", created: 1, model: "loopback-1",
    choices: [{ index: 0, delta, finish_reason: finish }],
  })}\n\n`;
  if (!sawTool) {
    const code = 'const r = await tools.mcp__fake__get_summary({});\nreturn typeof r === "string" ? r : JSON.stringify(r);';
    res.write(chunk({ role: "assistant", tool_calls: [{
      index: 0, id: "call_1", type: "function",
      function: { name: "codemode", arguments: JSON.stringify({ code }) },
    }] }, null));
    res.write(chunk({}, "tool_calls"));
  } else {
    res.write(chunk({ role: "assistant", content: "loopback tool answer" }, null));
    res.write(chunk({}, "stop"));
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
  if (req.url.endsWith("/events")) received.events.push(...(body.events ?? []));
  if (req.url.endsWith("/result")) received.result = body;
  res.writeHead(200).end("{}");
});
await new Promise((resolve) => callback.listen(0, "127.0.0.1", resolve));
const callbackBaseUrl = `http://127.0.0.1:${callback.address().port}`;

const port = 21500 + Math.floor(Math.random() * 400);
const base = `http://127.0.0.1:${port}`;
let log = "";
const host = spawn(process.execPath, ["src/host.mjs"], {
  env: {
    ...process.env, PORT: String(port), WEAVER_PLATFORM_TOKEN: TOKEN,
    WEAVER_RUNTIME_ID: RUNTIME_ID, WEAVER_DATA_DIR: dataDir,
    WEAVER_MODEL_MODE: "loopback", WEAVER_LOOPBACK_BASE_URL: modelUrl,
  },
  stdio: ["ignore", "pipe", "pipe"],
});
host.stdout.on("data", (chunk) => (log += chunk));
host.stderr.on("data", (chunk) => (log += chunk));

async function waitFor(predicate, label, timeoutMs = 40000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (await predicate()) return;
    await new Promise((resolve) => setTimeout(resolve, 100));
  }
  throw new Error(`timeout waiting for ${label}\nlog:\n${log}`.slice(0, 1500));
}

let exitCode = 0;
try {
  await waitFor(async () => { try { return (await fetch(`${base}/health`)).ok; } catch { return false; } }, "health");
  const accepted = await fetch(`${base}/runtime/v1/runs`, {
    method: "POST",
    headers: { "content-type": "application/json", authorization: `Bearer ${TOKEN}` },
    body: JSON.stringify({
      runId: RUN_ID,
      deploymentRevisionId: randomUUID(),
      agentVersionId: randomUUID(),
      runtimeId: RUNTIME_ID,
      artifact: { uri: "weaver-agent-data:sha256:" + "a".repeat(64), digest: "sha256:" + "a".repeat(64), manifest: {} },
      input: { message: "loopback tool please" },
      mcpServers: [{ id: "fake", transport: "streamable-http", url: mcpUrl, auth: { mode: "none" }, toolAllowlist: ["get_summary"] }],
      callbackBaseUrl,
    }),
  });
  if (accepted.status !== 202) throw new Error(`expected 202, got ${accepted.status}`);
  await waitFor(() => received.result !== null, "terminal result");
  if (received.result.outcome !== "succeeded") throw new Error(`unexpected result ${JSON.stringify(received.result)}`);
  if (received.result.output !== "loopback tool answer") throw new Error(`unexpected output ${JSON.stringify(received.result.output)}`);
  if (received.mcpCalls < 1) throw new Error("MCP tool was never called");
  if (!received.sawToolResult) throw new Error("the provider never received a tool result round");
  console.log(JSON.stringify({
    ok: true,
    modelRequests: received.modelRequests,
    mcpCalls: received.mcpCalls,
    output: received.result.output,
    outcome: received.result.outcome,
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
