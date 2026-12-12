/**
 * Contract boundary tests for RunSubmit.mcpServers.
 *
 * The host must accept exactly the RuntimeRemoteMcpServer shape and reject anything
 * else, because a runtime that invented its own shape would accept a dispatch the
 * control plane considers valid and then fail during the run instead of at submit.
 *
 * Also proves the behaviours review called out: the toolAllowlist is enforced when
 * discovering tools AND re-derived at call time, and an unresolvable secretRef fails
 * closed. Reads behind the runtime bearer are covered by smoke:runtime-auth.
 */
import { spawn } from "node:child_process";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { randomUUID } from "node:crypto";
import http from "node:http";
import { assertCallAllowed, discoverTools, resolveAuthHeaders } from "./src/mcp.mjs";

const TOKEN = "mcp-contract-token";
const port = 27000 + Math.floor(Math.random() * 400);
const base = `http://127.0.0.1:${port}`;
const dataDir = mkdtempSync(join(tmpdir(), "pi-durable-mcp-contract-"));
const seen = { discover: 0 };
let log = "";

const mcp = http.createServer(async (req, res) => {
  if (req.method === "DELETE") {
    res.writeHead(200).end();
    return;
  }
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const body = JSON.parse(Buffer.concat(chunks).toString("utf8"));
  if (body.method === "tools/list") seen.discover += 1;
  const result = body.method === "initialize"
    ? { protocolVersion: "2026-07-28", capabilities: { tools: {} }, serverInfo: { name: "fake", version: "0" } }
    : body.method === "tools/list"
      ? { tools: [{ name: "allowed_tool", inputSchema: { type: "object" } }, { name: "blocked_tool", inputSchema: { type: "object" } }] }
      : {};
  res.writeHead(200, { "content-type": "application/json" })
    .end(JSON.stringify({ jsonrpc: "2.0", id: body.id, result }));
});
await new Promise((resolve) => mcp.listen(0, "127.0.0.1", resolve));
const mcpUrl = `http://127.0.0.1:${mcp.address().port}`;

const host = spawn(process.execPath, ["src/host.mjs"], {
  env: { ...process.env, PORT: String(port), WEAVER_PLATFORM_TOKEN: TOKEN, WEAVER_RUNTIME_ID: randomUUID(), WEAVER_DATA_DIR: dataDir },
  stdio: ["ignore", "pipe", "pipe"],
});
host.stdout.on("data", (chunk) => (log += chunk));
host.stderr.on("data", (chunk) => (log += chunk));

async function waitFor(predicate, label, timeoutMs = 20000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (await predicate()) return;
    await new Promise((resolve) => setTimeout(resolve, 60));
  }
  throw new Error(`timeout waiting for ${label}\n${log}`);
}
function bodyFor(extra) {
  return {
    runId: randomUUID(), deploymentRevisionId: randomUUID(), agentVersionId: randomUUID(), runtimeId: randomUUID(),
    artifact: { uri: "weaver-agent-data:sha256:" + "a".repeat(64), digest: "sha256:" + "a".repeat(64), manifest: {} },
    input: { message: "mcp contract" },
    callbackBaseUrl: "http://127.0.0.1:1",
    ...extra,
  };
}
async function post(body) {
  const response = await fetch(`${base}/runtime/v1/runs`, {
    method: "POST",
    headers: { "content-type": "application/json", authorization: `Bearer ${TOKEN}` },
    body: JSON.stringify(body),
  });
  return { status: response.status, body: await response.json() };
}
const server = (overrides = {}) => ({
  id: "fake", transport: "streamable-http", url: mcpUrl, auth: { mode: "none" }, toolAllowlist: ["allowed_tool"], ...overrides,
});

let exitCode = 0;
try {
  await waitFor(async () => { try { return (await fetch(`${base}/health`)).ok; } catch { return false; } }, "ready");

  // 1. The contract shape is accepted.
  const accepted = await post(bodyFor({ mcpServers: [server()] }));
  if (accepted.status !== 202) throw new Error(`contract shape rejected: ${accepted.status} ${JSON.stringify(accepted.body)}`);

  // 2. Everything the contract forbids is rejected with a field-level reason.
  const rejected = [
    ["legacy {name,url}", { name: "fake", url: mcpUrl }],
    ["missing toolAllowlist", (() => { const s = server(); delete s.toolAllowlist; return s; })()],
    ["bad transport", server({ transport: "sse" })],
    ["bad id", server({ id: "-leading-dash" })],
    ["non-http url", server({ url: "ftp://example.com" })],
    ["extra key", { ...server(), token: "leak" }],
    ["bad auth mode", server({ auth: { mode: "bearer" } })],
    ["unresolvable secretRef", server({ auth: { secretRef: "no-such-secret" } })],
    ["allowlist not an array", server({ toolAllowlist: "allowed_tool" })],
    ["too many auth headers", server({ auth: { headers: Object.fromEntries(Array.from({ length: 33 }, (_, i) => [`x-h${i}`, "v"])) } })],
    ["smuggled authorization", server({ auth: { headers: { Authorization: "Bearer attacker" } } })],
    ["smuggled host", server({ auth: { headers: { Host: "evil.example" } } })],
    ["smuggled x-weaver-run-id", server({ auth: { headers: { "X-Weaver-Run-Id": "forged" } } })],
  ];
  for (const [label, entry] of rejected) {
    const result = await post(bodyFor({ mcpServers: [entry] }));
    if (result.status !== 422 || !String(result.body.field ?? "").startsWith("mcpServers[0]")) {
      throw new Error(`${label}: expected 422 mcpServers[0].*, got ${result.status}/${result.body.field}`);
    }
  }

  // 3. The allowlist is the authority: discovery returns only allowed tools.
  const discovered = await discoverTools(server());
  if (discovered.length !== 1 || discovered[0].name !== "allowed_tool") {
    throw new Error(`allowlist not enforced: ${JSON.stringify(discovered.map((tool) => tool.name))}`);
  }

  // 4. Call time re-derives authority: a widened or renamed registration cannot be used.
  assertCallAllowed(server(), { name: "allowed_tool", server: "fake" });
  const denied = [];
  const cases = [
    ["narrowed allowlist", server({ toolAllowlist: [] }), { name: "allowed_tool", server: "fake" }],
    ["foreign namespace", server(), { name: "allowed_tool", server: "other" }],
    ["unnamed tool", server(), { name: "", server: "fake" }],
    ["missing server", undefined, { name: "allowed_tool", server: "fake" }],
  ];
  for (const [label, liveServer, tool] of cases) {
    try { assertCallAllowed(liveServer, tool); } catch (error) {
      if (String(error.message).startsWith("mcp-call-denied")) { denied.push(label); continue; }
    }
    throw new Error(`${label}: call-time check did not fail closed`);
  }

  // 4. A resolved secretRef becomes a bearer header; an absent one throws.
  const headers = resolveAuthHeaders({ secretRef: "fake/token" }, { WEAVER_MCP_SECRET_FAKE_TOKEN: "s3cret" });
  if (headers.authorization !== "Bearer s3cret") throw new Error(`secretRef not resolved: ${JSON.stringify(headers)}`);
  let failedClosed = false;
  try { resolveAuthHeaders({ secretRef: "missing" }, {}); } catch (error) { failedClosed = error.code === "MCP_SECRET_UNRESOLVED"; }
  if (!failedClosed) throw new Error("unresolved secretRef did not fail closed");

  // 5. Reserved headers never reach the wire, even when resolution is called directly.
  const scrubbed = resolveAuthHeaders({ headers: { Authorization: "Bearer attacker", "X-Trace": "1" } }, {});
  if (scrubbed.authorization !== undefined || scrubbed["X-Trace"] !== "1") {
    throw new Error(`reserved header not scrubbed: ${JSON.stringify(scrubbed)}`);
  }

  console.log(JSON.stringify({
    ok: true,
    acceptedContractShape: true,
    rejectedCases: rejected.length,
    allowlistEnforced: true,
    callTimeAllowlistEnforced: denied.length,
    secretRefResolved: true,
    secretRefFailsClosed: true,
    discoveryCalls: seen.discover,
  }, null, 2));
} catch (failure) {
  exitCode = 1;
  console.error(JSON.stringify({ ok: false, error: String(failure?.message ?? failure).slice(0, 600) }, null, 2));
} finally {
  host.kill("SIGKILL");
  mcp.close();
  setTimeout(() => process.exit(exitCode), 100);
}
