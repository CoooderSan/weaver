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

/**
 * 合成 MCP：记录 method 与 X-Weaver-Run-Id，供同一 host 上 opt-in / 默认混配断言。
 *
 * @param {string} id - mcpServers[].id
 * @returns {Promise<{ id: string, url: string, close: () => void, methods: Array<{ method: string, runIdHeader: string | null }> }>}
 */
async function startMcp(id) {
  const methods = [];
  const server = http.createServer(async (req, res) => {
    const chunks = [];
    for await (const chunk of req) chunks.push(chunk);
    const body = JSON.parse(Buffer.concat(chunks).toString("utf8"));
    const method = typeof body.method === "string" ? body.method : "";
    const header = req.headers["x-weaver-run-id"] ?? null;
    if (method) methods.push({ method, runIdHeader: header == null ? null : String(header) });
    if (method === "tools/call") received.mcpCalls += 1;
    const result = body.method === "initialize"
      ? { protocolVersion: "2026-07-28", capabilities: { tools: {} }, serverInfo: { name: id, version: "0" } }
      : body.method === "tools/list"
        ? { tools: [{ name: "get_summary", description: id, inputSchema: { type: "object" } }] }
        : body.method === "tools/call"
          ? { content: [{ type: "text", text: `mcp-${id}` }] }
          : {};
    res.writeHead(200, { "content-type": "application/json" })
      .end(JSON.stringify({ jsonrpc: "2.0", id: body.id, result }));
  });
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  const address = server.address();
  if (!address || typeof address !== "object") {
    server.close();
    throw new Error(`failed to bind ${id}`);
  }
  return { id, url: `http://127.0.0.1:${address.port}`, close: () => server.close(), methods };
}

const optin = await startMcp("optin");
const plain = await startMcp("plain");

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
  // 两次独立 codemode：sandbox 一轮只稳定打到一只 MCP，混配需要分开调 opt-in 与默认服务。
  const nextTool = received.mcpCalls < 1
    ? "mcp__optin__get_summary"
    : received.mcpCalls < 2
      ? "mcp__plain__get_summary"
      : null;
  if (nextTool) {
    const code = `const r = await tools.${nextTool}({});\nreturn typeof r === "string" ? r : JSON.stringify(r);`;
    res.write(chunk({ role: "assistant", tool_calls: [{
      index: 0, id: `call_${received.mcpCalls + 1}`, type: "function",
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
    // 评测 recorder 必须绑定 id=精确 URL；未列入或仅写 id 的同一 host MCP 默认不发头。
    WEAVER_MCP_SEND_RUN_ID: `optin=${optin.url}`,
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
      mcpServers: [
        { id: "optin", transport: "streamable-http", url: optin.url, auth: { mode: "none" }, toolAllowlist: ["get_summary"] },
        { id: "plain", transport: "streamable-http", url: plain.url, auth: { mode: "none" }, toolAllowlist: ["get_summary"] },
      ],
      callbackBaseUrl,
    }),
  });
  if (accepted.status !== 202) throw new Error(`expected 202, got ${accepted.status}`);
  await waitFor(() => received.result !== null, "terminal result");
  if (received.result.outcome !== "succeeded") throw new Error(`unexpected result ${JSON.stringify(received.result)}`);
  if (received.result.output !== "loopback tool answer") throw new Error(`unexpected output ${JSON.stringify(received.result.output)}`);
  if (received.mcpCalls < 2) throw new Error(`expected both MCP tools, got ${received.mcpCalls}`);
  if (!received.sawToolResult) throw new Error("the provider never received a tool result round");
  const optinCalls = optin.methods.filter((row) => row.method === "tools/call");
  const plainCalls = plain.methods.filter((row) => row.method === "tools/call");
  if (optinCalls.length < 1 || optinCalls.some((row) => row.runIdHeader !== RUN_ID)) {
    throw new Error(`opt-in tools/call must send this Run ID: ${JSON.stringify(optin.methods)}`);
  }
  if (plainCalls.length < 1 || plainCalls.some((row) => row.runIdHeader)) {
    throw new Error(`default MCP on the same host must not receive the header: ${JSON.stringify(plain.methods)}`);
  }
  const leaked = [...optin.methods, ...plain.methods]
    .filter((row) => row.method && row.method !== "tools/call" && row.runIdHeader);
  if (leaked.length > 0) {
    throw new Error(`header leaked onto initialize/list/teardown: ${JSON.stringify(leaked)}`);
  }
  console.log(JSON.stringify({
    ok: true,
    modelRequests: received.modelRequests,
    mcpCalls: received.mcpCalls,
    output: received.result.output,
    outcome: received.result.outcome,
    optInHeader: optinCalls[0].runIdHeader,
    defaultOff: true,
    mixedSameHost: true,
  }, null, 2));
} catch (failure) {
  exitCode = 1;
  console.error(JSON.stringify({ ok: false, error: String(failure?.message ?? failure) }, null, 2));
} finally {
  host.kill("SIGKILL");
  callback.close();
  optin.close();
  plain.close();
  modelServer.close();
  setTimeout(() => process.exit(exitCode), 100);
}
