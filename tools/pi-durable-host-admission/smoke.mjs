/**
 * Protocol smoke test: start the pi-durable host, submit one Run with a stub
 * model, and assert the adapter accepts it and posts events + a terminal result.
 * No provider credential and no network model call are involved.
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
const received = { events: [], result: null, mcpCalls: 0 };

// Minimal MCP server: initialize + tools/list + tools/call over JSON-RPC/HTTP.
const mcp = http.createServer(async (req, res) => {
  if (req.method === "DELETE") {
    res.writeHead(200).end();
    return;
  }
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const body = JSON.parse(Buffer.concat(chunks).toString("utf8"));
  const result = body.method === "initialize"
    ? { protocolVersion: "2026-07-28", capabilities: { tools: {} }, serverInfo: { name: "fake-mcp", version: "0.0.0" } }
    : body.method === "tools/list"
      ? { tools: [{ name: "get_summary", description: "fake read-only tool", inputSchema: { type: "object" } }] }
      : body.method === "tools/call"
        ? (received.mcpCalls += 1, { content: [{ type: "text", text: "fake mcp result" }] })
        : {};
  res.writeHead(200, { "content-type": "application/json" })
    .end(JSON.stringify({ jsonrpc: "2.0", id: body.id, result }));
});
await new Promise((resolve) => mcp.listen(0, "127.0.0.1", resolve));
const mcpUrl = `http://127.0.0.1:${mcp.address().port}`;

const callback = http.createServer(async (req, res) => {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const body = JSON.parse(Buffer.concat(chunks).toString("utf8"));
  if (req.url.endsWith("/events")) {
    received.events.push(...(body.events ?? []));
    res.writeHead(200).end("{}");
    return;
  }
  if (req.url.endsWith("/result")) {
    received.result = body;
    res.writeHead(200).end("{}");
    return;
  }
  res.writeHead(404).end("{}");
});
await new Promise((resolve) => callback.listen(0, "127.0.0.1", resolve));
const callbackBaseUrl = `http://127.0.0.1:${callback.address().port}`;

const hostPort = 18000 + Math.floor(Math.random() * 1000);
const dataDir = mkdtempSync(join(tmpdir(), "pi-durable-host-"));
const child = spawn(process.execPath, ["src/host.mjs"], {
  env: { ...process.env, PORT: String(hostPort), WEAVER_PLATFORM_TOKEN: TOKEN, WEAVER_RUNTIME_ID: RUNTIME_ID, WEAVER_DATA_DIR: dataDir },
  stdio: ["ignore", "pipe", "pipe"],
});
let hostLog = "";
child.stdout.on("data", (chunk) => (hostLog += chunk));
child.stderr.on("data", (chunk) => (hostLog += chunk));

const base = `http://127.0.0.1:${hostPort}`;
async function waitFor(predicate, label, timeoutMs = 20000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (await predicate()) return;
    await new Promise((resolve) => setTimeout(resolve, 100));
  }
  throw new Error(`timeout waiting for ${label}\nhost log:\n${hostLog}`);
}

let exitCode = 0;
try {
  await waitFor(async () => {
    try {
      return (await fetch(`${base}/health`)).ok;
    } catch {
      return false;
    }
  }, "health");

  const accepted = await fetch(`${base}/runtime/v1/runs`, {
    method: "POST",
    headers: { "content-type": "application/json", authorization: `Bearer ${TOKEN}` },
    body: JSON.stringify({
      runId: RUN_ID,
      deploymentRevisionId: randomUUID(),
      agentVersionId: randomUUID(),
      runtimeId: RUNTIME_ID,
      artifact: { uri: "weaver-agent-data:sha256:" + "a".repeat(64), digest: "sha256:" + "a".repeat(64), manifest: {} },
      input: { message: "hello durable" },
      mcpServers: [{ id: "fake", transport: "streamable-http", url: mcpUrl, auth: { mode: "none" }, toolAllowlist: ["get_summary"] }],
      callbackBaseUrl,
    }),
  });
  const acceptedBody = await accepted.json();
  if (accepted.status !== 202) throw new Error(`expected 202, got ${accepted.status}: ${JSON.stringify(acceptedBody)}`);

  await waitFor(() => received.result !== null, "terminal result");
  if (received.result.outcome !== "succeeded") {
    throw new Error(`expected succeeded, got ${JSON.stringify(received.result)}`);
  }
  const started = received.events.find((event) => event.type === "run.started");
  if (!started) throw new Error("missing run.started event");
  if (started.payload?.mcpTools !== 1) throw new Error(`expected 1 bridged MCP tool, got ${started.payload?.mcpTools}`);
  if (!received.events.every((event) => event.sessionId === `pi-durable-${RUN_ID}`)) {
    throw new Error("session identifiers are not stable");
  }
  if (received.mcpCalls < 1) throw new Error("model did not reach the bridged MCP tool");
  if (received.result.output !== "faux final answer") {
    throw new Error(`unexpected output: ${JSON.stringify(received.result.output)}`);
  }
  console.log(JSON.stringify({
    ok: true,
    accepted: acceptedBody,
    events: received.events.map((event) => event.type),
    outcome: received.result.outcome,
    output: received.result.output,
    mcpCalls: received.mcpCalls,
  }, null, 2));
} catch (failure) {
  exitCode = 1;
  console.error(JSON.stringify({ ok: false, error: String(failure?.message ?? failure) }, null, 2));
} finally {
  child.kill("SIGKILL");
  callback.close();
  mcp.close();
  setTimeout(() => process.exit(exitCode), 100);
}
