/**
 * An MCP tools/call with isError true must stay a failure for codemode.
 * Returning only the text, or a schema-less structuredOutput, would hide that.
 */
import http from "node:http";
import { spawn } from "node:child_process";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { randomUUID } from "node:crypto";
import { registerMcpTools } from "./src/mcp.mjs";

const TOKEN = "smoke-platform-token";
const RUNTIME_ID = randomUUID();
const RUN_ID = randomUUID();
const dataDir = mkdtempSync(join(tmpdir(), "pi-durable-mcp-is-error-"));
const received = { events: [], result: null, modelRequests: 0 };

const mcp = http.createServer(async (req, res) => {
  if (req.method === "DELETE") {
    res.writeHead(200).end();
    return;
  }
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const body = JSON.parse(Buffer.concat(chunks).toString("utf8"));
  const result = body.method === "initialize"
    ? { protocolVersion: "2025-06-18", capabilities: { tools: {} }, serverInfo: { name: "fake", version: "0" } }
    : body.method === "tools/list"
      ? { tools: [{ name: "get_summary", description: "fake", inputSchema: { type: "object" } }] }
      : body.method === "tools/call"
        ? { content: [{ type: "text", text: "quote rejected" }], isError: true }
        : {};
  res.writeHead(body.method === "notifications/initialized" ? 202 : 200, {
    "content-type": "application/json",
    ...(body.method === "initialize" ? { "mcp-session-id": "is-error" } : {}),
  }).end(body.method === "notifications/initialized" ? "" : JSON.stringify({ jsonrpc: "2.0", id: body.id, result }));
});
await new Promise((resolve) => mcp.listen(0, "127.0.0.1", resolve));
const mcpUrl = `http://127.0.0.1:${mcp.address().port}`;

const modelServer = http.createServer(async (req, res) => {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const body = JSON.parse(Buffer.concat(chunks).toString("utf8"));
  received.modelRequests += 1;
  const sawTool = (body.messages ?? []).some((message) => message.role === "tool");
  res.writeHead(200, { "content-type": "text/event-stream", "cache-control": "no-cache" });
  const chunk = (delta, finish) => `data: ${JSON.stringify({
    id: "loopback-1", object: "chat.completion.chunk", created: 1, model: "loopback-1",
    choices: [{ index: 0, delta, finish_reason: finish }],
  })}\n\n`;
  if (!sawTool) {
    // 不捕获异常。isError 被丢掉时脚本会成功返回正文；保留时 codemode 会把这次调用记成失败
    const code = 'const r = await tools.mcp__fake__get_summary({});\nreturn typeof r === "string" ? r : JSON.stringify(r);';
    res.write(chunk({ role: "assistant", tool_calls: [{
      index: 0, id: "call_1", type: "function",
      function: { name: "codemode", arguments: JSON.stringify({ code }) },
    }] }, null));
    res.write(chunk({}, "tool_calls"));
  } else {
    const toolText = (body.messages ?? [])
      .filter((message) => message.role === "tool")
      .map((message) => typeof message.content === "string" ? message.content : JSON.stringify(message.content))
      .join("\n");
    res.write(chunk({ role: "assistant", content: toolText }, null));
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

const port = 21900 + Math.floor(Math.random() * 400);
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

/**
 * @param {() => Promise<boolean> | boolean} predicate 成功条件
 * @param {string} label 超时时写进错误的名字
 * @param {number} timeoutMs 最长等待毫秒
 * @returns {Promise<void>}
 */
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
  const registered = [];
  const registry = { install: (extension) => registered.push(...(extension.tools ?? [])) };
  const spec = { id: "fake", transport: "streamable-http", url: mcpUrl, auth: { mode: "none" }, toolAllowlist: ["get_summary"] };
  const count = await registerMcpTools(registry, [spec], ["get_summary"]);
  if (count !== 1) throw new Error(`expected one tool, got ${count}`);
  const direct = await registered[0].execute({});
  if (direct.isError !== true) throw new Error(`isError was dropped: ${JSON.stringify(direct)}`);
  if (Object.prototype.hasOwnProperty.call(direct, "structuredOutput")) {
    throw new Error("schema-less structuredOutput was written back");
  }
  if (!String(direct.output?.[0]?.text ?? "").includes("quote rejected")) {
    throw new Error(`failure text missing: ${JSON.stringify(direct)}`);
  }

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
      mcpServers: [spec],
      callbackBaseUrl,
    }),
  });
  if (accepted.status !== 202) throw new Error(`expected 202, got ${accepted.status}`);
  await waitFor(() => received.result !== null, "terminal result");
  const output = String(received.result?.output ?? "");
  const failed = output.includes("Script failed") || output.includes("Script error");
  if (!failed || !output.includes("quote rejected")) {
    throw new Error(`isError was treated as ordinary success text: ${output}`);
  }
  console.log(JSON.stringify({
    ok: true,
    directIsError: true,
    output,
    outcome: received.result?.outcome ?? null,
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
