/**
 * stdio -> HTTP bridge for an MCP server that only speaks stdio.
 *
 * Some real MCP servers (the GitLab one, for instance) are stdio processes. The
 * host talks JSON-RPC over HTTP, so this process spawns the server, forwards
 * requests over its stdin/stdout, and exposes one HTTP endpoint that accepts the
 * same JSON-RPC bodies. It keeps no state beyond the pending request map.
 */
import { spawn } from "node:child_process";
import { createServer } from "node:http";
import { appendFileSync } from "node:fs";

const [command, ...args] = process.argv.slice(2);
if (!command) {
  console.error("usage: mcp-stdio-bridge.mjs <command> [args...]");
  process.exit(2);
}

const child = spawn(command, args, { stdio: ["pipe", "pipe", "pipe"], env: process.env });
let buffer = "";
const pending = new Map();

child.stdout.on("data", (chunk) => {
  buffer += chunk.toString("utf8");
  let index;
  while ((index = buffer.indexOf("\n")) >= 0) {
    const line = buffer.slice(0, index).trim();
    buffer = buffer.slice(index + 1);
    if (!line) continue;
    let message;
    try { message = JSON.parse(line); } catch { continue; }
    // Notifications have no id; only responses resolve a pending call.
    if (message.id === undefined || message.id === null) continue;
    const entry = pending.get(String(message.id));
    if (!entry) continue;
    pending.delete(String(message.id));
    entry.resolve(message);
  }
});

child.stderr.on("data", (chunk) => process.stderr.write(`[mcp-child] ${chunk}`));
child.on("exit", (code) => {
  for (const entry of pending.values()) entry.reject(new Error(`mcp child exited (${code})`));
  pending.clear();
  process.exit(0);
});

let nextId = 1;
function forward(request) {
  return new Promise((resolve, reject) => {
    const id = String(request.id ?? `bridge-${nextId++}`);
    pending.set(id, { resolve, reject });
    child.stdin.write(`${JSON.stringify({ ...request, id })}\n`);
    setTimeout(() => {
      if (!pending.has(id)) return;
      pending.delete(id);
      reject(new Error(`mcp request ${id} timed out`));
    }, 120_000).unref();
  });
}

const port = Number(process.env.WEAVER_MCP_BRIDGE_PORT ?? 0);
const server = createServer(async (req, res) => {
  if (req.method !== "POST") {
    res.writeHead(405).end();
    return;
  }
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  let request;
  try {
    request = JSON.parse(Buffer.concat(chunks).toString("utf8"));
  } catch {
    res.writeHead(400, { "content-type": "application/json" })
      .end(JSON.stringify({ jsonrpc: "2.0", id: null, error: { code: -32700, message: "parse error" } }));
    return;
  }
  if (process.env.WEAVER_MCP_BRIDGE_LOG) {
    appendFileSync(process.env.WEAVER_MCP_BRIDGE_LOG, `${JSON.stringify({
      method: request.method,
      id: request.id,
      tool: request.params?.name ?? null,
    })}\n`);
  }
  try {
    const response = await forward(request);
    res.writeHead(200, { "content-type": "application/json" }).end(JSON.stringify(response));
  } catch (failure) {
    res.writeHead(200, { "content-type": "application/json" }).end(JSON.stringify({
      jsonrpc: "2.0", id: request.id ?? null,
      error: { code: -32000, message: String(failure?.message ?? failure).slice(0, 200) },
    }));
  }
});

server.listen(port, "127.0.0.1", () => {
  const address = server.address();
  console.log(JSON.stringify({ bridge: "listening", port: address.port, command }));
});

for (const signal of ["SIGTERM", "SIGINT"]) {
  process.on(signal, () => { child.kill("SIGKILL"); process.exit(0); });
}
