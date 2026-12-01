/**
 * Real model + real Grafana backend through an in-repo read-only MCP adapter.
 *
 * The official mcp-grafana binary cannot be fetched on this network and the Grafana
 * server exposes no MCP endpoint, so the adapter in e2e/grafana-mcp-server.mjs stands
 * in. It is labelled as an in-repo adapter wherever this run is reported: what it
 * proves is that the host's MCP bridge works against a second real backend with a
 * different tool shape, not that the official Grafana MCP server was validated.
 *
 * Requires DEEPSEEK_API_KEY, GRAFANA_URL and GRAFANA_TOKEN.
 */
import { spawn } from "node:child_process";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { randomUUID } from "node:crypto";
import http from "node:http";

for (const name of ["DEEPSEEK_API_KEY", "GRAFANA_URL", "GRAFANA_TOKEN"]) {
  if (!process.env[name]) throw new Error(`${name} is required`);
}

const TOKEN = "real-grafana-token";
const RUNTIME_ID = randomUUID();
const RUN_ID = randomUUID();
const dataDir = mkdtempSync(join(tmpdir(), "pi-durable-grafana-"));
const received = { result: null };
let log = "";

function capture(child, prefix) {
  child.stdout.on("data", (chunk) => (log += chunk));
  child.stderr.on("data", (chunk) => (log += `[${prefix}] ${chunk}`));
  return child;
}

const grafanaMcp = capture(spawn(process.execPath, ["e2e/grafana-mcp-server.mjs"], {
  env: { ...process.env, WEAVER_GRAFANA_MCP_PORT: "0" },
  stdio: ["ignore", "pipe", "pipe"],
}), "grafana-mcp");

const callback = http.createServer(async (req, res) => {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const body = JSON.parse(Buffer.concat(chunks).toString("utf8"));
  if (req.url.endsWith("/result")) received.result = body;
  res.writeHead(200).end("{}");
});
await new Promise((resolve) => callback.listen(0, "127.0.0.1", resolve));

const port = 26500 + Math.floor(Math.random() * 400);
const base = `http://127.0.0.1:${port}`;
let host;
let exitCode = 0;
try {
  let mcpPort = null;
  const deadline = Date.now() + 20000;
  while (Date.now() < deadline) {
    const match = log.match(/\{"grafanaMcp":"listening","port":(\d+)/);
    if (match) { mcpPort = Number(match[1]); break; }
    await new Promise((resolve) => setTimeout(resolve, 100));
  }
  if (!mcpPort) throw new Error(`grafana MCP adapter did not start\n${log.slice(-400)}`);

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
        message: "Call the grafana tool list_datasources, then answer with the datasource names you got, comma separated.",
      },
      mcpServers: [{ id: "grafana", transport: "streamable-http", url: `http://127.0.0.1:${mcpPort}`, auth: { mode: "none" }, toolAllowlist: ["list_datasources"] }],
      callbackBaseUrl: `http://127.0.0.1:${callback.address().port}`,
    }),
  });
  if (accepted.status !== 202) throw new Error(`submit rejected: ${accepted.status}`);

  const settleBy = Date.now() + 180000;
  while (Date.now() < settleBy && received.result === null) {
    await new Promise((resolve) => setTimeout(resolve, 500));
  }
  if (received.result === null) throw new Error(`run did not settle\n${log.slice(-800)}`);
  if (received.result.outcome !== "succeeded") throw new Error(`outcome ${received.result.outcome}`);

  const answer = String(received.result.output ?? "");
  if (!/datasource/i.test(answer) && !answer.includes("Prometheus")) {
    throw new Error(`answer does not mention the datasources: ${JSON.stringify(answer.slice(0, 200))}`);
  }

  console.log(JSON.stringify({
    ok: true,
    model: process.env.WEAVER_MODEL_ID ?? "deepseek-flash",
    mcpServer: "in-repo read-only Grafana adapter (NOT the official mcp-grafana)",
    backend: process.env.GRAFANA_URL,
    usage: received.result.usage ?? null,
    outcome: received.result.outcome,
    output: answer.slice(0, 240),
  }, null, 2));
} catch (failure) {
  exitCode = 1;
  console.error(JSON.stringify({ ok: false, error: String(failure?.message ?? failure).slice(0, 700) }, null, 2));
} finally {
  host?.kill("SIGKILL");
  grafanaMcp.kill("SIGKILL");
  callback.close();
  setTimeout(() => process.exit(exitCode), 200);
}
