/**
 * Multi-step tool chain with a real model and a real MCP server.
 *
 * The prompt forces at least two distinct GitLab tools: find a project, then read
 * something from it. One codemode script may issue both calls; what matters is
 * that the model plans, observes and continues rather than issuing a single call.
 *
 * Requires DEEPSEEK_API_KEY, GITLAB_PERSONAL_ACCESS_TOKEN, and GITLAB_API_URL.
 * GITLAB_API_URL has no snapshot default; the caller must supply a GitLab API origin.
 */
import { spawn } from "node:child_process";
import { mkdtempSync, existsSync, readFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { randomUUID } from "node:crypto";
import http from "node:http";

if (!process.env.DEEPSEEK_API_KEY) throw new Error("DEEPSEEK_API_KEY is required");
if (!process.env.GITLAB_PERSONAL_ACCESS_TOKEN) throw new Error("GITLAB_PERSONAL_ACCESS_TOKEN is required");
// 发布快照不得回落内网 GitLab；未设置时直接失败，避免可执行默认值泄漏内部 origin
if (!process.env.GITLAB_API_URL) throw new Error("GITLAB_API_URL is required");

const TOKEN = "real-chain-token";
const RUNTIME_ID = randomUUID();
const RUN_ID = randomUUID();
const dataDir = mkdtempSync(join(tmpdir(), "pi-durable-chain-"));
const bridgeLog = join(dataDir, "bridge.log");
const received = { result: null, events: [] };
let log = "";

function capture(child, prefix) {
  child.stdout.on("data", (chunk) => (log += chunk));
  child.stderr.on("data", (chunk) => (log += `[${prefix}] ${chunk}`));
  return child;
}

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

const callback = http.createServer(async (req, res) => {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const body = JSON.parse(Buffer.concat(chunks).toString("utf8"));
  if (req.url.endsWith("/events")) received.events.push(...(body.events ?? []));
  if (req.url.endsWith("/result")) received.result = body;
  res.writeHead(200).end("{}");
});
await new Promise((resolve) => callback.listen(0, "127.0.0.1", resolve));

const port = 26000 + Math.floor(Math.random() * 400);
const base = `http://127.0.0.1:${port}`;
let host;
let exitCode = 0;
try {
  const deadline = Date.now() + 20000;
  let mcpPort = null;
  while (Date.now() < deadline) {
    const match = log.match(/\{"bridge":"listening","port":(\d+)/);
    if (match) { mcpPort = Number(match[1]); break; }
    await new Promise((resolve) => setTimeout(resolve, 100));
  }
  if (!mcpPort) throw new Error("bridge did not start");

  host = capture(spawn(process.execPath, ["src/host.mjs"], {
    env: {
      ...process.env, PORT: String(port), WEAVER_PLATFORM_TOKEN: TOKEN,
      WEAVER_RUNTIME_ID: RUNTIME_ID, WEAVER_DATA_DIR: dataDir,
      WEAVER_MODEL_MODE: "real", WEAVER_MODEL_ID: process.env.WEAVER_MODEL_ID ?? "deepseek-flash",
    },
    stdio: ["ignore", "pipe", "pipe"],
  }), "host");

  const readyBy = Date.now() + 20000;
  while (Date.now() < readyBy) {
    try { if ((await fetch(`${base}/health`)).ok) break; } catch { /* starting */ }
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
        message: "Do this in two steps. Step 1: call the gitlab tool search_repositories with search \"weaver\". "
          + "Step 2: take the first project you found and call get_file_contents on its README.md. "
          + "Then answer in one sentence naming the project and whether the README was readable.",
      },
      mcpServers: [{ id: "gitlab", transport: "streamable-http", url: `http://127.0.0.1:${mcpPort}`, auth: { mode: "none" }, toolAllowlist: ["search_repositories", "get_file_contents"] }],
      callbackBaseUrl: `http://127.0.0.1:${callback.address().port}`,
    }),
  });
  if (accepted.status !== 202) throw new Error(`submit rejected: ${accepted.status}`);

  const settleBy = Date.now() + 240000;
  while (Date.now() < settleBy && received.result === null) {
    await new Promise((resolve) => setTimeout(resolve, 500));
  }
  if (received.result === null) throw new Error(`run did not settle\n${log.slice(-1200)}`);
  if (received.result.outcome !== "succeeded") throw new Error(`outcome ${received.result.outcome}`);

  const calls = existsSync(bridgeLog)
    ? readFileSync(bridgeLog, "utf8").trim().split("\n").filter(Boolean).map((line) => JSON.parse(line))
    : [];
  const toolNames = [...new Set(calls.filter((entry) => entry.method === "tools/call" && entry.tool).map((entry) => entry.tool))];
  if (toolNames.length < 2) {
    throw new Error(`expected at least two distinct tools, saw ${JSON.stringify(toolNames)}`);
  }
  if (!received.result.usage || received.result.usage.outputTokens <= 0) {
    throw new Error("no usage recorded for the chained run");
  }

  console.log(JSON.stringify({
    ok: true,
    model: process.env.WEAVER_MODEL_ID ?? "deepseek-flash",
    distinctTools: toolNames,
    toolCalls: calls.filter((entry) => entry.method === "tools/call").length,
    usage: received.result.usage,
    outcome: received.result.outcome,
    output: String(received.result.output ?? "").slice(0, 240),
  }, null, 2));
} catch (failure) {
  exitCode = 1;
  console.error(JSON.stringify({ ok: false, error: String(failure?.message ?? failure).slice(0, 700) }, null, 2));
} finally {
  host?.kill("SIGKILL");
  bridge.kill("SIGKILL");
  callback.close();
  setTimeout(() => process.exit(exitCode), 200);
}
