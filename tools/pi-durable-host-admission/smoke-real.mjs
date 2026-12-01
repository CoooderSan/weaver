/**
 * Real end-to-end smoke: DeepSeek (api.deepseek.com, deepseek-flash) drives a
 * codemode script that calls a real third-party MCP server (GitLab), against the
 * real GitLab backend. No stubs on either side.
 *
 * Requires DEEPSEEK_API_KEY, GITLAB_PERSONAL_ACCESS_TOKEN, and GITLAB_API_URL.
 * GITLAB_API_URL has no snapshot default; the caller must supply a GitLab API origin.
 */
import { spawn } from "node:child_process";
import { mkdtempSync, readFileSync, existsSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { randomUUID } from "node:crypto";
import http from "node:http";

const TOKEN = "real-smoke-token";
const RUNTIME_ID = randomUUID();
const RUN_ID = randomUUID();
const dataDir = mkdtempSync(join(tmpdir(), "pi-durable-real-"));
const bridgeLog = join(dataDir, "bridge.log");
if (!process.env.DEEPSEEK_API_KEY) throw new Error("DEEPSEEK_API_KEY is required");
if (!process.env.GITLAB_PERSONAL_ACCESS_TOKEN) throw new Error("GITLAB_PERSONAL_ACCESS_TOKEN is required");
// 发布快照不得回落内网 GitLab；未设置时直接失败，避免可执行默认值泄漏内部 origin
if (!process.env.GITLAB_API_URL) throw new Error("GITLAB_API_URL is required");

let log = "";
function capture(child, prefix) {
  child.stdout.on("data", (chunk) => (log += chunk));
  child.stderr.on("data", (chunk) => (log += `[${prefix}] ${chunk}`));
  return child;
}

// 1. Real MCP server (GitLab) behind the stdio -> HTTP bridge.
const bridge = capture(spawn(process.execPath, [
  "src/mcp-stdio-bridge.mjs", "node", "e2e/node_modules/@modelcontextprotocol/server-gitlab/dist/index.js",
], {
  env: {
    ...process.env,
    GITLAB_API_URL: process.env.GITLAB_API_URL,
    WEAVER_MCP_BRIDGE_LOG: bridgeLog,
  },
  stdio: ["ignore", "pipe", "pipe"],
}), "bridge");

async function bridgePort(timeoutMs = 20000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const match = log.match(/\{"bridge":"listening","port":(\d+)/);
    if (match) return Number(match[1]);
    await new Promise((resolve) => setTimeout(resolve, 100));
  }
  throw new Error(`bridge did not start\n${log}`.slice(0, 800));
}

// 2. Platform callback receiver.
const received = { events: [], result: null };
const callback = http.createServer(async (req, res) => {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const body = JSON.parse(Buffer.concat(chunks).toString("utf8"));
  if (req.url.endsWith("/events")) received.events.push(...(body.events ?? []));
  if (req.url.endsWith("/result")) received.result = body;
  res.writeHead(200).end("{}");
});
await new Promise((resolve) => callback.listen(0, "127.0.0.1", resolve));

const port = 25000 + Math.floor(Math.random() * 400);
const base = `http://127.0.0.1:${port}`;
let host;
let exitCode = 0;
try {
  const mcpPort = await bridgePort();
  host = capture(spawn(process.execPath, ["src/host.mjs"], {
    env: {
      ...process.env,
      PORT: String(port),
      WEAVER_PLATFORM_TOKEN: TOKEN,
      WEAVER_RUNTIME_ID: RUNTIME_ID,
      WEAVER_DATA_DIR: dataDir,
      WEAVER_MODEL_MODE: "real",
      WEAVER_MODEL_ID: process.env.WEAVER_MODEL_ID ?? "deepseek-flash",
    },
    stdio: ["ignore", "pipe", "pipe"],
  }), "host");

  const deadline = Date.now() + 20000;
  while (Date.now() < deadline) {
    try { if ((await fetch(`${base}/health`)).ok) break; } catch { /* not up yet */ }
    await new Promise((resolve) => setTimeout(resolve, 200));
  }

  const accepted = await fetch(`${base}/runtime/v1/runs`, {
    method: "POST",
    headers: { "content-type": "application/json", authorization: `Bearer ${TOKEN}` },
    body: JSON.stringify({
      runId: RUN_ID,
      deploymentRevisionId: randomUUID(),
      agentVersionId: randomUUID(),
      runtimeId: RUNTIME_ID,
      artifact: { uri: "weaver-agent-data:sha256:" + "a".repeat(64), digest: "sha256:" + "a".repeat(64), manifest: {} },
      conversationId: randomUUID(),
      input: {
        message: "Use the gitlab tools.search_repositories tool to search for projects matching \"weaver\". "
          + "Then answer with one short sentence that includes the number of projects returned.",
      },
      mcpServers: [{ id: "gitlab", transport: "streamable-http", url: `http://127.0.0.1:${mcpPort}`, auth: { mode: "none" }, toolAllowlist: ["search_repositories", "get_file_contents"] }],
      callbackBaseUrl: `http://127.0.0.1:${callback.address().port}`,
    }),
  });
  if (accepted.status !== 202) throw new Error(`submit rejected: ${accepted.status}`);

  const settleBy = Date.now() + 180000;
  while (Date.now() < settleBy && received.result === null) {
    await new Promise((resolve) => setTimeout(resolve, 500));
  }
  if (received.result === null) throw new Error(`run did not settle\n${log.slice(-1500)}`);
  if (received.result.outcome !== "succeeded") throw new Error(`outcome ${received.result.outcome}: ${JSON.stringify(received.result).slice(0, 400)}`);

  const bridgeCalls = existsSync(bridgeLog)
    ? readFileSync(bridgeLog, "utf8").trim().split("\n").filter(Boolean).map((line) => JSON.parse(line))
    : [];
  const toolCalls = bridgeCalls.filter((entry) => entry.method === "tools/call").length;
  if (toolCalls < 1) throw new Error(`the model never called an MCP tool (bridge saw ${bridgeCalls.length} requests)`);

  console.log(JSON.stringify({
    ok: true,
    model: process.env.WEAVER_MODEL_ID ?? "deepseek-flash",
    provider: "api.deepseek.com",
    mcpServer: "gitlab (real)",
    mcpTools: bridgeCalls.filter((entry) => entry.method === "tools/list").length ? "listed" : "not-listed",
    toolCalls,
    events: received.events.map((event) => event.type),
    outcome: received.result.outcome,
    output: String(received.result.output ?? "").slice(0, 300),
  }, null, 2));
} catch (failure) {
  exitCode = 1;
  console.error(JSON.stringify({ ok: false, error: String(failure?.message ?? failure).slice(0, 800) }, null, 2));
} finally {
  host?.kill("SIGKILL");
  bridge.kill("SIGKILL");
  callback.close();
  setTimeout(() => process.exit(exitCode), 200);
}
